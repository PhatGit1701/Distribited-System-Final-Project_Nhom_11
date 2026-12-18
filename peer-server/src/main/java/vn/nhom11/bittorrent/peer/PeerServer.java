package vn.nhom11.bittorrent.peer;

import vn.nhom11.bittorrent.shared.*;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.logging.*;

/** Dispatcher accepts sockets and a bounded worker pool serves persistent peer sessions. */
public final class PeerServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(PeerServer.class.getName());
    private final ChunkStore store;
    private final UploadPolicy policy;
    private final ServerSocket listener;
    private final ThreadPoolExecutor workers;
    private final java.util.Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Integer> sessions = new java.util.HashMap<>();
    private final ConcurrentHashMap<String, LongAdder> uploaded = new ConcurrentHashMap<>();
    private volatile boolean running;
    private Thread dispatcher;

    public PeerServer(int port, ChunkStore store, UploadPolicy policy, int workerCount, int queueSize) throws IOException {
        if (workerCount < 1 || queueSize < 1) throw new IllegalArgumentException();
        this.store = store;
        this.policy = policy;
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(port));
        var workerIds = new AtomicInteger();
        workers = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueSize), r -> new Thread(r, "peer-worker-" + workerIds.incrementAndGet()),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public int port() { return listener.getLocalPort(); }
    public Map<String, Long> uploadedBytes() {
        return uploaded.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey, e -> e.getValue().sum()));
    }
    public synchronized void start() {
        if (running || listener.isClosed()) throw new IllegalStateException("Server already started or closed");
        running = true;
        dispatcher = new Thread(this::acceptLoop, "peer-dispatcher");
        dispatcher.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = listener.accept();
                LOG.fine("Dispatcher accepted " + socket.getRemoteSocketAddress());
                socket.setSoTimeout(15000);
                connections.add(socket);
                try {
                    workers.execute(() -> serve(socket));
                } catch (RejectedExecutionException e) {
                    connections.remove(socket);
                    socket.close();
                    LOG.fine("Worker queue full");
                }
            } catch (IOException e) {
                if (running) LOG.log(Level.WARNING, "Accept failed", e);
            }
        }
    }

    private void serve(Socket socket) {
        String peerId = null;
        try (socket;
             var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
             var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()))) {
            WireCodec.Request first = WireCodec.readRequest(in);
            if (!(first instanceof WireCodec.Handshake handshake)) {
                respond(out, WireProtocol.ERROR);
                return;
            }
            if (handshake.fileId() != null && !handshake.fileId().equals(store.metadata().fileId())) {
                respond(out, WireProtocol.CHUNK_NOT_FOUND);
                return;
            }
            peerId = handshake.peerId();
            synchronized (sessions) { sessions.merge(peerId, 1, Integer::sum); }
            LOG.fine("Worker " + Thread.currentThread().getName() + " serving " + peerId);
            while (running) {
                WireCodec.Request request = WireCodec.readRequest(in);
                if (request instanceof WireCodec.UploadReport) {
                    // Remote reports do not establish local verified-download credit.
                    continue;
                }
                if (!(request instanceof WireCodec.ChunkRequest chunk)) {
                    respond(out, WireProtocol.ERROR);
                    continue;
                }
                if (!chunk.fileId().equals(store.metadata().fileId()) || !store.hasVerifiedChunk(chunk.chunkIndex())) {
                    respond(out, WireProtocol.CHUNK_NOT_FOUND);
                } else if (!policy.canUpload(peerId, store.isComplete())) {
                    respond(out, WireProtocol.CHOKED);
                } else {
                    byte[] data;
                    try {
                        data = store.readChunk(chunk.chunkIndex());
                    } catch (IOException e) {
                        LOG.log(Level.WARNING, "Local chunk read failed", e);
                        respond(out, WireProtocol.ERROR);
                        continue;
                    }
                    WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.OK_DATA, chunk.chunkIndex(), data));
                    out.flush();
                    uploaded.computeIfAbsent(peerId, ignored -> new LongAdder()).add(data.length);
                    LOG.fine("Uploaded chunk " + chunk.chunkIndex() + " to " + peerId + " (" + data.length + " bytes)");
                }
            }
        } catch (EOFException | SocketException e) {
            LOG.fine("Peer disconnected");
        } catch (IOException e) {
            LOG.log(Level.FINE, "Peer session ended", e);
        } finally {
            connections.remove(socket);
            if (peerId != null) {
                synchronized (sessions) {
                    Integer count = sessions.get(peerId);
                    if (count != null && count == 1) {
                        sessions.remove(peerId);
                        policy.disconnected(peerId);
                    } else if (count != null) sessions.put(peerId, count - 1);
                }
            }
        }
    }

    private static void respond(DataOutputStream out, byte status) throws IOException {
        WireCodec.writeResponse(out, new WireCodec.Response(status, -1, new byte[0]));
        out.flush();
    }

    @Override public synchronized void close() {
        running = false;
        try { listener.close(); } catch (IOException ignored) {}
        for (Socket socket : connections) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        workers.shutdownNow();
        if (dispatcher != null) {
            try { dispatcher.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
}
