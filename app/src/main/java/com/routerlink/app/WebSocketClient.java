package com.routerlink.app;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 WebSocket client (text + binary messages), by hand
 * so RouterLink needs no extra dependency.
 *
 * <p>Supports {@code ws://} and {@code wss://} (with normal certificate and
 * hostname verification), fragmented messages, ping/pong keepalive and the
 * close handshake. Client frames are masked as the RFC requires.
 *
 * <p>{@link #connect()} blocks until the handshake finishes or fails, then
 * a reader thread delivers messages to the listener. {@link #sendText} is
 * safe to call from any thread.
 */
public final class WebSocketClient {

    public interface Listener {
        void onOpen();

        void onMessage(String text);

        /** Binary message (TCP tunnel frames, protocol v2). */
        default void onBinary(byte[] data) {
        }

        /** The connection ended; {@code reason} is human-readable. */
        void onClosed(String reason);
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int MAX_MESSAGE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final long PING_INTERVAL_MS = 15_000;

    private static final int OP_CONTINUATION = 0x0;
    private static final int OP_TEXT = 0x1;
    private static final int OP_BINARY = 0x2;
    private static final int OP_CLOSE = 0x8;
    private static final int OP_PING = 0x9;
    private static final int OP_PONG = 0xA;

    /** Creates a connected socket; lets the caller bind the
     *  connection (and its DNS) to a specific network. */
    public interface SocketFactory {
        Socket createConnected(String host, int port, int timeoutMs)
                throws IOException;
    }

    private final URI uri;
    private final Listener listener;
    private final SocketFactory socketFactory;
    private final SecureRandom random = new SecureRandom();
    private final Object writeLock = new Object();

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean open;
    private volatile boolean closeSent;
    private Thread readerThread;
    private Thread pingThread;

    public WebSocketClient(String url, Listener listener) {
        this(url, listener, null);
    }

    public WebSocketClient(String url, Listener listener,
                           SocketFactory socketFactory) {
        this.socketFactory = socketFactory;
        this.uri = URI.create(url.trim());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("ws") && !scheme.equals("wss")) {
            throw new IllegalArgumentException("Relay URL must start with ws:// or wss://");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("Relay URL has no host: " + url);
        }
        this.listener = listener;
    }

    public boolean isOpen() {
        return open;
    }

    /** Connects and performs the handshake. Blocks; call off the UI thread. */
    public void connect() throws IOException {
        boolean secure = "wss".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() != -1 ? uri.getPort() : (secure ? 443 : 80);

        Socket raw;
        if (socketFactory != null) {
            raw = socketFactory.createConnected(
                    uri.getHost(), port, CONNECT_TIMEOUT_MS);
        } else {
            raw = new Socket();
            raw.connect(new InetSocketAddress(uri.getHost(), port),
                    CONNECT_TIMEOUT_MS);
        }
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);

        Socket connected = raw;
        if (secure) {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, uri.getHost(), port, true);
            SSLParameters params = ssl.getSSLParameters();
            params.setServerNames(java.util.Collections.singletonList(
                    new SNIHostName(uri.getHost())));
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            ssl.startHandshake();
            connected = ssl;
        }
        socket = connected;
        out = connected.getOutputStream();
        InputStream in = connected.getInputStream();

        handshake(in);
        open = true;
        listener.onOpen();

        readerThread = new Thread(() -> readLoop(in), "routerlink-ws-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        pingThread = new Thread(this::pingLoop, "routerlink-ws-ping");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    private void handshake(InputStream in) throws IOException {
        byte[] keyBytes = new byte[16];
        random.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);

        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) {
            path += "?" + uri.getRawQuery();
        }
        String hostHeader = uri.getPort() != -1
                ? uri.getHost() + ":" + uri.getPort() : uri.getHost();

        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "User-Agent: RouterLink/0.2\r\n"
                + "\r\n";
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String headers = readHttpHeaders(in);
        String firstLine = headers.split("\r\n", 2)[0];
        if (!firstLine.contains(" 101")) {
            throw new IOException("Relay refused the WebSocket upgrade: " + firstLine);
        }
        String expectedAccept = Base64.getEncoder().encodeToString(sha1(key + WS_GUID));
        boolean acceptOk = false;
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim()
                    .equalsIgnoreCase("Sec-WebSocket-Accept")
                    && line.substring(colon + 1).trim().equals(expectedAccept)) {
                acceptOk = true;
            }
        }
        if (!acceptOk) {
            throw new IOException("Relay sent a bad Sec-WebSocket-Accept header");
        }
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        int b;
        while ((b = in.read()) != -1) {
            buffer.write(b);
            if (buffer.size() > MAX_HEADER_BYTES) {
                throw new IOException("Relay handshake headers too large");
            }
            matched = (b == end[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) {
                return new String(buffer.toByteArray(), StandardCharsets.US_ASCII);
            }
        }
        throw new EOFException("Relay closed the connection during handshake");
    }

    private static byte[] sha1(String text) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-1")
                    .digest(text.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IOException("SHA-1 unavailable", e);
        }
    }

    /** Sends one text message. Returns false when the socket is closed. */
    public boolean sendText(String text) {
        if (!open) {
            return false;
        }
        try {
            writeFrame(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            closeSocket();
            return false;
        }
    }

    /** Sends one binary message. Returns false when the socket is closed. */
    public boolean sendBinary(byte[] data) {
        if (!open) {
            return false;
        }
        try {
            writeFrame(OP_BINARY, data);
            return true;
        } catch (IOException e) {
            closeSocket();
            return false;
        }
    }

    /** Starts the close handshake and closes the socket. */
    public void close() {
        // Never write to the socket on the caller's thread: Disconnect
        // is tapped on the UI thread and a main-thread socket write
        // throws NetworkOnMainThreadException, crashing the app.
        boolean sendClose = !closeSent && open;
        closeSent = true;
        open = false;
        Thread closer = new Thread(() -> {
            if (sendClose) {
                try {
                    writeFrame(OP_CLOSE, new byte[0]);
                } catch (Exception ignored) {
                    // Closing anyway.
                }
            }
            closeSocket();
        }, "routerlink-ws-close");
        closer.setDaemon(true);
        closer.start();
    }

    private void closeSocket() {
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }

    private void pingLoop() {
        while (open) {
            try {
                Thread.sleep(PING_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (!open) {
                return;
            }
            try {
                writeFrame(OP_PING, new byte[0]);
            } catch (IOException e) {
                closeSocket();
                return;
            }
        }
    }

    private void readLoop(InputStream in) {
        String reason = "Connection closed";
        ByteArrayOutputStream fragmented = null;
        int fragmentedOpcode = OP_TEXT;
        try {
            while (open) {
                int b0 = readByte(in);
                int b1 = readByte(in);
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long length = b1 & 0x7F;
                if (length == 126) {
                    length = (readByte(in) << 8) | readByte(in);
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | readByte(in);
                    }
                }
                if (length > MAX_MESSAGE_BYTES) {
                    throw new IOException("Relay message too large: " + length + " bytes");
                }
                byte[] maskKey = new byte[4];
                if (masked) {
                    readFully(in, maskKey);
                }
                byte[] payload = new byte[(int) length];
                readFully(in, payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= maskKey[i % 4];
                    }
                }

                switch (opcode) {
                    case OP_PING:
                        writeFrame(OP_PONG, payload);
                        break;
                    case OP_PONG:
                        break;
                    case OP_CLOSE:
                        reason = "Relay closed the connection";
                        if (!closeSent) {
                            closeSent = true;
                            try {
                                writeFrame(OP_CLOSE, payload);
                            } catch (IOException ignored) {
                                // Closing anyway.
                            }
                        }
                        open = false;
                        break;
                    case OP_TEXT:
                    case OP_BINARY:
                        if (fin) {
                            if (opcode == OP_BINARY) {
                                listener.onBinary(payload);
                            } else {
                                listener.onMessage(new String(payload, StandardCharsets.UTF_8));
                            }
                        } else {
                            fragmented = new ByteArrayOutputStream();
                            fragmentedOpcode = opcode;
                            fragmented.write(payload);
                        }
                        break;
                    case OP_CONTINUATION:
                        if (fragmented != null) {
                            fragmented.write(payload);
                            if (fragmented.size() > MAX_MESSAGE_BYTES) {
                                throw new IOException("Relay message too large");
                            }
                            if (fin) {
                                if (fragmentedOpcode == OP_BINARY) {
                                    listener.onBinary(fragmented.toByteArray());
                                } else {
                                    listener.onMessage(new String(
                                            fragmented.toByteArray(), StandardCharsets.UTF_8));
                                }
                                fragmented = null;
                            }
                        }
                        break;
                    default:
                        throw new IOException("Unknown WebSocket opcode " + opcode);
                }
            }
        } catch (EOFException e) {
            reason = "Relay closed the connection";
        } catch (IOException e) {
            if (open) {
                reason = "Connection lost: " + e.getMessage();
            }
        } finally {
            boolean wasOpen = open;
            open = false;
            closeSocket();
            if (pingThread != null) {
                pingThread.interrupt();
            }
            if (wasOpen || closeSent) {
                listener.onClosed(reason);
            }
        }
    }

    private void writeFrame(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            OutputStream stream = out;
            if (stream == null) {
                throw new IOException("Not connected");
            }
            ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
            frame.write(0x80 | opcode);
            int length = payload.length;
            if (length < 126) {
                frame.write(0x80 | length);
            } else if (length <= 0xFFFF) {
                frame.write(0x80 | 126);
                frame.write((length >> 8) & 0xFF);
                frame.write(length & 0xFF);
            } else {
                frame.write(0x80 | 127);
                for (int shift = 56; shift >= 0; shift -= 8) {
                    frame.write((int) ((length >> shift) & 0xFF));
                }
            }
            byte[] maskKey = new byte[4];
            random.nextBytes(maskKey);
            frame.write(maskKey);
            for (int i = 0; i < payload.length; i++) {
                frame.write(payload[i] ^ maskKey[i % 4]);
            }
            stream.write(frame.toByteArray());
            stream.flush();
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) {
            throw new EOFException();
        }
        return b;
    }

    private static void readFully(InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read == -1) {
                throw new EOFException();
            }
            offset += read;
        }
    }
}
