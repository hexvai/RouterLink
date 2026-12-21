//! RouterLink desktop SOCKS5 helper.
//!
//! Usage: routerlink-helper <relay-url> <6-digit PIN> [socks-port]
//! Example:
//!   routerlink-helper https://routerlink-relay.example.workers.dev 123456
//!
//! Then open the router page in a separate Chrome profile (an
//! already-running Chrome ignores --proxy-server):
//!   chrome --user-data-dir=%TEMP%\rl --proxy-server=socks5://127.0.0.1:1080 http://192.168.0.1/
//!
//! The helper joins the RouterLink session with the PIN, waits for the
//! customer to tap Allow on the phone, then multiplexes SOCKS5 TCP
//! connections over one authenticated WebSocket to the relay. Frames:
//! [type:1][connection id:4 BE][payload] — OPEN carries only a port;
//! the phone always connects to its detected gateway.

use std::collections::HashMap;
use std::net::Ipv4Addr;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use futures_util::{SinkExt, StreamExt};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::Message;

const FRAME_OPEN: u8 = 0x01;
const FRAME_OPEN_OK: u8 = 0x02;
const FRAME_OPEN_FAIL: u8 = 0x03;
const FRAME_DATA: u8 = 0x04;
const FRAME_CLOSE: u8 = 0x05;
const CHUNK: usize = 32 * 1024;
const ALLOWED_PORTS: [u16; 4] = [80, 443, 8080, 8443];

enum Event {
    OpenOk,
    OpenFail(String),
    Data(Vec<u8>),
    Close,
}

struct Tunnel {
    /// Frames to the relay, drained by the WebSocket writer task.
    out: mpsc::Sender<Message>,
    /// The customer's router gateway IP, sent by the phone with
    /// consent. Only this IP may be opened through the tunnel, so
    /// the browser Host header always matches the real router.
    gateway: Ipv4Addr,
    conns: Mutex<HashMap<u32, mpsc::UnboundedSender<Event>>>,
    next_id: AtomicU32,
}

impl Tunnel {
    async fn send_frame(&self, kind: u8, id: u32, payload: &[u8]) -> bool {
        let mut frame = Vec::with_capacity(5 + payload.len());
        frame.push(kind);
        frame.extend_from_slice(&id.to_be_bytes());
        frame.extend_from_slice(payload);
        self.out.send(Message::Binary(frame.into())).await.is_ok()
    }
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 3 {
        eprintln!("Usage: {} <relay-url> <6-digit PIN> [socks-port]", args[0]);
        eprintln!(
            "Example: {} https://routerlink-relay.example.workers.dev 123456",
            args[0]
        );
        std::process::exit(2);
    }
    let relay = args[1].trim_end_matches('/').to_string();
    let pin = args[2].clone();
    let socks_port: u16 = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(1080);
    if pin.len() != 6 || !pin.chars().all(|c| c.is_ascii_digit()) {
        eprintln!("PIN must be the 6-digit code from the customer's phone.");
        std::process::exit(2);
    }

    // Join the session (same endpoint as the browser; token in JSON).
    // ureq is blocking; run it off the async runtime.
    let join_relay = relay.clone();
    let join_pin = pin.clone();
    let join_body = tokio::task::spawn_blocking(move || {
        ureq::post(&format!("{join_relay}/api/join"))
            .timeout(Duration::from_secs(15))
            .send_json(ureq::json!({ "code": join_pin }))
            .map_err(|e| match e {
                ureq::Error::Status(code, resp) => format!(
                    "join failed (HTTP {code}): {}",
                    resp.into_string().unwrap_or_default()
                ),
                other => format!("cannot reach relay: {other}"),
            })?
            .into_string()
            .map_err(|e| format!("bad relay reply: {e}"))
    })
    .await
    .unwrap_or_else(|_| fatal("join task failed"))
    .unwrap_or_else(|e| fatal(&e));
    let join = json_lite::parse(&join_body);
    let join_token = join.get_str("joinToken").unwrap_or_default();
    let expires_at = join.get_i64("expiresAt").unwrap_or(0);
    if join_token.is_empty() {
        fatal("relay did not return a join token (old relay version?)");
    }

    // Authenticated WebSocket to the relay.
    let ws_url = format!(
        "{}/helper?code={}&token={}",
        relay
            .replacen("https://", "wss://", 1)
            .replacen("http://", "ws://", 1),
        pin,
        join_token
    );
    let (ws, _) = tokio_tungstenite::connect_async(&ws_url)
        .await
        .unwrap_or_else(|e| fatal(&format!("helper WebSocket failed: {e}")));
    let (mut ws_write, mut ws_read) = ws.split();
    println!("Connected to relay. Waiting for the customer to tap Allow…");

    // Wait for consent before opening the SOCKS port.
    let consent = tokio::time::timeout(Duration::from_secs(180), async {
        while let Some(message) = ws_read.next().await {
            match message {
                Ok(Message::Text(text)) if text.contains("\"consent\"") => {
                    let allowed = text.contains("\"allowed\":true")
                        || text.contains("\"allowed\": true");
                    let gateway = json_lite::parse(&text)
                        .get_str("gateway")
                        .and_then(|g| g.parse::<Ipv4Addr>().ok())
                        .filter(|ip| is_private_ipv4(*ip));
                    return (allowed, gateway);
                }
                Ok(Message::Close(_)) => return (false, None),
                Ok(_) => continue,
                Err(_) => return (false, None),
            }
        }
        (false, None)
    })
    .await;
    let gateway = match consent {
        Ok((true, Some(gateway))) => {
            println!("Customer allowed access. Router gateway: {gateway}");
            gateway
        }
        Ok((true, None)) => fatal(
            "phone did not send its gateway IP; update the RouterLink app",
        ),
        Ok((false, _)) => fatal("customer denied access or session ended"),
        Err(_) => fatal("customer did not approve in time"),
    };

    let (out_tx, mut out_rx) = mpsc::channel::<Message>(256);
    let tunnel = Arc::new(Tunnel {
        out: out_tx,
        gateway,
        conns: Mutex::new(HashMap::new()),
        next_id: AtomicU32::new(1),
    });

    // WebSocket writer task.
    tokio::spawn(async move {
        while let Some(message) = out_rx.recv().await {
            if ws_write.send(message).await.is_err() {
                break;
            }
        }
    });

    // WebSocket reader task: dispatch tunnel frames to connections.
    {
        let tunnel = tunnel.clone();
        tokio::spawn(async move {
            while let Some(message) = ws_read.next().await {
                match message {
                    Ok(Message::Binary(frame)) => dispatch(&tunnel, &frame),
                    Ok(Message::Ping(payload)) => {
                        let _ = tunnel.out.send(Message::Pong(payload)).await;
                    }
                    Ok(Message::Close(_)) | Err(_) => break,
                    Ok(_) => {}
                }
            }
            if let Ok(mut conns) = tunnel.conns.lock() {
                for (_, tx) in conns.drain() {
                    let _ = tx.send(Event::Close);
                }
            }
            println!("Tunnel closed.");
            std::process::exit(0);
        });
    }

    // Session expiry: close everything and exit.
    if expires_at > 0 {
        tokio::spawn(async move {
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);
            let wait = (expires_at - now).max(0) as u64;
            tokio::time::sleep(Duration::from_millis(wait)).await;
            println!("Session expired. Closing tunnel.");
            std::process::exit(0);
        });
    }

    let listener = TcpListener::bind(("127.0.0.1", socks_port))
        .await
        .unwrap_or_else(|e| fatal(&format!("cannot listen on 127.0.0.1:{socks_port}: {e}")));
    println!("SOCKS5 proxy ready on 127.0.0.1:{socks_port}");
    println!("Only {gateway} is allowed through this tunnel.");
    println!();
    println!("Open the router page with this command (separate Chrome");
    println!("profile, so an already-running Chrome cannot ignore the");
    println!("proxy flag):");
    println!();
    println!(
        "  chrome --user-data-dir=%TEMP%\\rl --proxy-server=socks5://127.0.0.1:{socks_port} http://{gateway}/"
    );
    println!();
    println!("Ctrl+C to stop.");

    loop {
        match listener.accept().await {
            Ok((stream, _)) => {
                let tunnel = tunnel.clone();
                tokio::spawn(handle_socks(stream, tunnel));
            }
            Err(_) => break,
        }
    }
}

fn dispatch(tunnel: &Tunnel, frame: &[u8]) {
    if frame.len() < 5 {
        return;
    }
    let kind = frame[0];
    let id = u32::from_be_bytes([frame[1], frame[2], frame[3], frame[4]]);
    let tx = match tunnel.conns.lock() {
        Ok(conns) => conns.get(&id).cloned(),
        Err(_) => None,
    };
    if let Some(tx) = tx {
        let event = match kind {
            FRAME_OPEN_OK => Event::OpenOk,
            FRAME_OPEN_FAIL => {
                Event::OpenFail(String::from_utf8_lossy(&frame[5..]).to_string())
            }
            FRAME_DATA => Event::Data(frame[5..].to_vec()),
            FRAME_CLOSE => Event::Close,
            _ => return,
        };
        let _ = tx.send(event);
    }
}

async fn handle_socks(mut stream: TcpStream, tunnel: Arc<Tunnel>) {
    let _ = stream.set_nodelay(true);
    let (ip, port) = match socks_handshake(&mut stream).await {
        Some(target) => target,
        None => return,
    };
    if ip != tunnel.gateway || !ALLOWED_PORTS.contains(&port) {
        eprintln!(
            "Refused {ip}:{port} - only the router gateway {} is allowed. Open http://{}/",
            tunnel.gateway, tunnel.gateway
        );
        let _ = stream.write_all(&socks_reply(0x02)).await; // not allowed
        return;
    }

    let id = tunnel.next_id.fetch_add(1, Ordering::SeqCst);
    let (tx, mut rx) = mpsc::unbounded_channel::<Event>();
    if let Ok(mut conns) = tunnel.conns.lock() {
        conns.insert(id, tx);
    }
    if !tunnel.send_frame(FRAME_OPEN, id, &port.to_be_bytes()).await {
        cleanup(&tunnel, id);
        return;
    }

    // Wait for the phone to open the router connection.
    match tokio::time::timeout(Duration::from_secs(15), rx.recv()).await {
        Ok(Some(Event::OpenOk)) => {}
        Ok(Some(Event::OpenFail(reason))) => {
            eprintln!("Router connection refused: {reason}");
            let _ = stream.write_all(&socks_reply(0x05)).await;
            cleanup(&tunnel, id);
            return;
        }
        _ => {
            let _ = stream.write_all(&socks_reply(0x05)).await;
            cleanup(&tunnel, id);
            return;
        }
    }
    if stream.write_all(&socks_reply(0x00)).await.is_err() {
        tunnel.send_frame(FRAME_CLOSE, id, &[]).await;
        cleanup(&tunnel, id);
        return;
    }
    println!("Tunnel #{id} -> {ip}:{port}");

    let (mut read_half, mut write_half) = stream.into_split();

    // Browser -> tunnel.
    let reader_tunnel = tunnel.clone();
    let writer = tokio::spawn(async move {
        let mut buf = vec![0u8; CHUNK];
        loop {
            match read_half.read(&mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if !reader_tunnel.send_frame(FRAME_DATA, id, &buf[..n]).await {
                        break;
                    }
                }
            }
        }
        reader_tunnel.send_frame(FRAME_CLOSE, id, &[]).await;
    });

    // Tunnel -> browser.
    while let Some(event) = rx.recv().await {
        match event {
            Event::Data(data) => {
                if write_half.write_all(&data).await.is_err() {
                    break;
                }
            }
            Event::Close => break,
            _ => {}
        }
    }
    let _ = write_half.shutdown().await;
    cleanup(&tunnel, id);
    writer.abort();
}

fn cleanup(tunnel: &Tunnel, id: u32) {
    if let Ok(mut conns) = tunnel.conns.lock() {
        conns.remove(&id);
    }
}

/// SOCKS5 greeting + CONNECT. Returns (ipv4, port). Domain and IPv6
/// destinations are refused: Chrome should open the router by IP.
async fn socks_handshake(stream: &mut TcpStream) -> Option<(Ipv4Addr, u16)> {
    let mut head = [0u8; 2];
    stream.read_exact(&mut head).await.ok()?;
    if head[0] != 0x05 {
        return None;
    }
    let mut methods = vec![0u8; head[1] as usize];
    stream.read_exact(&mut methods).await.ok()?;
    stream.write_all(&[0x05, 0x00]).await.ok()?; // no authentication

    let mut req = [0u8; 4];
    stream.read_exact(&mut req).await.ok()?;
    if req[0] != 0x05 || req[1] != 0x01 {
        let _ = stream.write_all(&socks_reply(0x07)).await;
        return None;
    }
    match req[3] {
        0x01 => {
            let mut addr = [0u8; 6];
            stream.read_exact(&mut addr).await.ok()?;
            let ip = Ipv4Addr::new(addr[0], addr[1], addr[2], addr[3]);
            let port = u16::from_be_bytes([addr[4], addr[5]]);
            Some((ip, port))
        }
        0x03 => {
            let mut len = [0u8; 1];
            stream.read_exact(&mut len).await.ok()?;
            let mut rest = vec![0u8; len[0] as usize + 2];
            stream.read_exact(&mut rest).await.ok()?;
            let _ = stream.write_all(&socks_reply(0x08)).await; // use the router IP
            None
        }
        _ => {
            let _ = stream.write_all(&socks_reply(0x08)).await;
            None
        }
    }
}

fn socks_reply(code: u8) -> [u8; 10] {
    [0x05, code, 0x00, 0x01, 127, 0, 0, 1, 0, 0]
}

fn is_private_ipv4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 10
        || (o[0] == 172 && (16..=31).contains(&o[1]))
        || (o[0] == 192 && o[1] == 168)
}

fn fatal(message: &str) -> ! {
    eprintln!("RouterLink helper: {message}");
    std::process::exit(1);
}

/// Minimal JSON field extraction for the join response, so the helper
/// needs no serde dependency.
mod json_lite {
    pub struct Value(String);

    pub fn parse(body: &str) -> Value {
        Value(body.to_string())
    }

    impl Value {
        pub fn get_str(&self, key: &str) -> Option<String> {
            let needle = format!("\"{key}\"");
            let start = self.0.find(&needle)? + needle.len();
            let rest = self.0[start..].trim_start();
            let rest = rest.strip_prefix(':')?.trim_start();
            let rest = rest.strip_prefix('"')?;
            let end = rest.find('"')?;
            Some(rest[..end].to_string())
        }

        pub fn get_i64(&self, key: &str) -> Option<i64> {
            let needle = format!("\"{key}\"");
            let start = self.0.find(&needle)? + needle.len();
            let rest = self.0[start..].trim_start();
            let rest = rest.strip_prefix(':')?.trim_start();
            let digits: String = rest
                .chars()
                .take_while(|c| c.is_ascii_digit() || *c == '-')
                .collect();
            digits.parse().ok()
        }
    }
}
