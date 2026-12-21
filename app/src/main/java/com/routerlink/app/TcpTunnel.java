package com.routerlink.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Transparent TCP tunnel (protocol v2): multiplexed binary frames over
 * the relay WebSocket, one frame stream per TCP connection to the
 * router. Nothing is rewritten — Chrome on the technician's desktop
 * speaks native HTTP/HTTPS to the router's real IP through the
 * SOCKS5 helper, the relay, and this phone.
 *
 * <p>Frame format: {@code [type:1][connection id:4 BE][payload]}.
 * OPEN carries only a port; the target host is always the gateway
 * detected on the customer's Wi-Fi, on a whitelisted web port.
 * Connections are refused until the customer taps Allow
 * ({@link #setConsent(boolean)}).
 */
public final class TcpTunnel {

    /** Sends one binary frame to the relay. */
    public interface Sender {
        boolean send(byte[] frame);
    }

    /** Opens a socket to the router; on Android bound to Wi-Fi. */
    public interface SocketFactory {
        Socket create() throws IOException;
    }

    public interface Logger {
        void log(String line);
    }

    static final int FRAME_OPEN = 0x01;
    static final int FRAME_OPEN_OK = 0x02;
    static final int FRAME_OPEN_FAIL = 0x03;
    static final int FRAME_DATA = 0x04;
    static final int FRAME_CLOSE = 0x05;

    private static final int HEADER_BYTES = 5;
    private static final int CHUNK_BYTES = 32 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int IDLE_TIMEOUT_MS = 5 * 60_000;
    private static final int MAX_CONNECTIONS = 32;
    /** Per-connection outbound queue: a slow router must never block
     *  the WebSocket reader thread (and with it every other tunnel). */
    private static final int WRITE_QUEUE_CHUNKS = 128;

    private static final Set<Integer> ALLOWED_PORTS = new HashSet<>();

    static {
        for (int port : new int[]{80, 443, 8080, 8443}) {
            ALLOWED_PORTS.add(port);
        }
    }

    private final String gatewayIp;
    private final Sender sender;
    private final SocketFactory socketFactory;
    private final Logger logger;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "routerlink-tunnel");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentHashMap<Integer, Connection> connections =
            new ConcurrentHashMap<>();
    private final AtomicBoolean consent = new AtomicBoolean(false);
    private volatile boolean shutdown;

    public TcpTunnel(String gatewayIp, Sender sender,
                     SocketFactory socketFactory, Logger logger) {
        this.gatewayIp = gatewayIp;
        this.sender = sender;
        this.socketFactory = socketFactory;
        this.logger = logger;
    }

    /** Customer Allow/Deny. Denying closes every live connection. */
    public void setConsent(boolean allowed) {
        consent.set(allowed);
        if (!allowed) {
            closeAll("consent denied");
        }
    }

    public boolean hasConsent() {
        return consent.get();
    }

    public int connectionCount() {
        return connections.size();
    }

    /** Handles one binary frame from the relay. Safe from any thread. */
    public void handleFrame(byte[] frame) {
        if (shutdown || frame == null || frame.length < HEADER_BYTES) {
            return;
        }
        int type = frame[0] & 0xFF;
        int id = readId(frame);
        switch (type) {
            case FRAME_OPEN:
                handleOpen(id, frame);
                break;
            case FRAME_DATA:
                Connection connection = connections.get(id);
                if (connection != null) {
                    connection.write(frame, HEADER_BYTES, frame.length - HEADER_BYTES);
                }
                break;
            case FRAME_CLOSE:
                closeConnection(id, "closed by helper", false);
                break;
            default:
                logger.log("Ignored unknown tunnel frame type " + type);
        }
    }

    private void handleOpen(int id, byte[] frame) {
        if (frame.length < HEADER_BYTES + 2) {
            sendFail(id, "bad OPEN frame");
            return;
        }
        int port = ((frame[HEADER_BYTES] & 0xFF) << 8)
                | (frame[HEADER_BYTES + 1] & 0xFF);
        if (!consent.get()) {
            sendFail(id, "waiting for customer approval");
            return;
        }
        if (!ALLOWED_PORTS.contains(port)) {
            sendFail(id, "port not allowed: " + port);
            return;
        }
        if (!PrivateIp.isPrivateIpv4(gatewayIp)) {
            sendFail(id, "router address is not a private IP");
            return;
        }
        if (connections.size() >= MAX_CONNECTIONS) {
            sendFail(id, "too many connections");
            return;
        }
        if (connections.containsKey(id)) {
            sendFail(id, "connection id already in use");
            return;
        }
        executor.execute(() -> openConnection(id, port));
    }

    private void openConnection(int id, int port) {
        Socket socket;
        try {
            socket = socketFactory.create();
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(IDLE_TIMEOUT_MS);
            socket.connect(new InetSocketAddress(gatewayIp, port),
                    CONNECT_TIMEOUT_MS);
        } catch (IOException e) {
            sendFail(id, "cannot reach router port " + port + ": " + e.getMessage());
            return;
        }
        if (shutdown || !consent.get()) {
            closeQuietly(socket);
            sendFail(id, "session ended");
            return;
        }
        Connection connection = new Connection(id, socket);
        if (connections.putIfAbsent(id, connection) != null) {
            closeQuietly(socket);
            sendFail(id, "connection id already in use");
            return;
        }
        sender.send(frame(FRAME_OPEN_OK, id, null, 0, 0));
        logger.log("Tunnel #" + id + " open -> " + gatewayIp + ":" + port);
        executor.execute(connection::writeLoop);
        executor.execute(() -> pump(id, socket));
    }

    /** Router socket -> relay DATA frames. */
    private void pump(int id, Socket socket) {
        byte[] buffer = new byte[CHUNK_BYTES];
        try {
            InputStream in = socket.getInputStream();
            int read;
            while (!shutdown && (read = in.read(buffer)) != -1) {
                if (read > 0 && !sender.send(frame(FRAME_DATA, id, buffer, 0, read))) {
                    break;
                }
            }
        } catch (IOException ignored) {
            // Router closed, idle timeout, or local close: all end here.
        } finally {
            closeConnection(id, "router closed", true);
        }
    }

    private void closeConnection(int id, String reason, boolean notifyHelper) {
        Connection connection = connections.remove(id);
        if (connection != null) {
            connection.close();
            logger.log("Tunnel #" + id + " closed (" + reason + ")");
            if (notifyHelper && !shutdown) {
                sender.send(frame(FRAME_CLOSE, id, null, 0, 0));
            }
        }
    }

    private void closeAll(String reason) {
        for (Integer id : connections.keySet()) {
            closeConnection(id, reason, true);
        }
    }

    /** Stops the tunnel immediately: every router socket closes. */
    public void shutdown() {
        shutdown = true;
        consent.set(false);
        for (Connection connection : connections.values()) {
            connection.close();
        }
        connections.clear();
        executor.shutdownNow();
    }

    private void sendFail(int id, String reason) {
        byte[] payload = reason.getBytes(StandardCharsets.UTF_8);
        sender.send(frame(FRAME_OPEN_FAIL, id, payload, 0, payload.length));
        logger.log("Tunnel #" + id + " refused: " + reason);
    }

    static byte[] frame(int type, int id, byte[] payload, int offset, int length) {
        byte[] frame = new byte[HEADER_BYTES + length];
        frame[0] = (byte) type;
        frame[1] = (byte) (id >>> 24);
        frame[2] = (byte) (id >>> 16);
        frame[3] = (byte) (id >>> 8);
        frame[4] = (byte) id;
        if (length > 0) {
            System.arraycopy(payload, offset, frame, HEADER_BYTES, length);
        }
        return frame;
    }

    static int readId(byte[] frame) {
        return ((frame[1] & 0xFF) << 24) | ((frame[2] & 0xFF) << 16)
                | ((frame[3] & 0xFF) << 8) | (frame[4] & 0xFF);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private final class Connection {
        private final int id;
        private final Socket socket;
        private final BlockingQueue<byte[]> writeQueue =
                new ArrayBlockingQueue<>(WRITE_QUEUE_CHUNKS);
        private volatile boolean closed;

        Connection(int id, Socket socket) {
            this.id = id;
            this.socket = socket;
        }

        /**
         * Relay DATA -> queue. Called on the WebSocket reader thread:
         * never blocks. If this router is too slow to drain its
         * queue, only this connection is dropped.
         */
        void write(byte[] data, int offset, int length) {
            if (closed || length == 0) {
                return;
            }
            byte[] chunk = Arrays.copyOfRange(data, offset, offset + length);
            if (!writeQueue.offer(chunk)) {
                logger.log("Tunnel #" + id
                        + " write queue full (slow router), closing it only");
                closeConnection(id, "slow router, write queue full", true);
            }
        }

        /** Queue -> router socket, on this connection's own thread. */
        void writeLoop() {
            try {
                OutputStream out = socket.getOutputStream();
                while (!closed) {
                    byte[] chunk = writeQueue.take();
                    out.write(chunk);
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                if (!closed) {
                    closeConnection(id, "router write failed", true);
                }
            }
        }

        void close() {
            closed = true;
            writeQueue.clear();
            closeQuietly(socket);
        }
    }
}
