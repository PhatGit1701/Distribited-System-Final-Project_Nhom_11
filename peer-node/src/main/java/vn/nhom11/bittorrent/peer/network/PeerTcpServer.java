package vn.nhom11.bittorrent.peer.network;

import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.peer.service.TitForTatManager;
import java.io.*;
import java.net.*;
import java.util.Set;
import java.util.concurrent.*;

/**
 * Student 2 — Multithreaded Peer Server ("Seeder/Uploader"):
 * Implements the server side of a peer using the Dispatcher/Worker thread model (Fig. 3-3).
 */
public final class PeerTcpServer implements Runnable, AutoCloseable {
    private static final int MAX_WORKERS = 16;
    private static final int MAX_QUEUE = 128;
    private static final int READ_TIMEOUT_MS = 5000;

    public interface UploadListener {
        void onChunkUploaded(String fileName, int chunkIndex, int bytes, String remotePeer, String remoteAddress);
    }

    private final int requestedPort;
    private final ChunkStore store;
    private final TitForTatManager policy;
    private final BandwidthLimiter uploadLimiter;
    private final UploadListener uploadListener;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = new ThreadPoolExecutor(
            MAX_WORKERS, MAX_WORKERS, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_QUEUE),
            r -> new Thread(r, "peer-upload-worker"),
            new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean running;
    private volatile ServerSocket listener;
    private Thread dispatcher;

    public PeerTcpServer(int port, ChunkStore store, TitForTatManager policy) {
        this(port, store, policy, null, null);
    }

    public PeerTcpServer(int port, ChunkStore store, TitForTatManager policy, BandwidthLimiter uploadLimiter) {
        this(port, store, policy, uploadLimiter, null);
    }

    public PeerTcpServer(int port, ChunkStore store, TitForTatManager policy, BandwidthLimiter uploadLimiter, UploadListener uploadListener) {
        this.requestedPort = port;
        this.store = store;
        this.policy = policy;
        this.uploadLimiter = uploadLimiter;
        this.uploadListener = uploadListener;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        if (workers.isShutdown()) throw new IOException("Server is closed");
        listener = new ServerSocket();
        try {
            listener.bind(new InetSocketAddress(requestedPort));
        } catch (IOException e) {
            listener.close();
            throw e;
        }
        running = true;
        dispatcher = new Thread(this, "peer-tcp-dispatcher");
        dispatcher.start();
    }

    public synchronized int port() {
        return listener == null ? requestedPort : listener.getLocalPort();
    }

    @Override
    public void run() {
        while (running) {
            try {
                Socket socket = listener.accept();
                if (!running) {
                    closeQuietly(socket);
                    continue;
                }
                clients.add(socket);
                try {
                    socket.setSoTimeout(READ_TIMEOUT_MS);
                    workers.execute(() -> {
                        try {
                            new PeerConnectionWorker(socket, store, policy, uploadLimiter, uploadListener).run();
                        } finally {
                            closeQuietly(socket);
                            clients.remove(socket);
                        }
                    });
                } catch (IOException | RejectedExecutionException e) {
                    clients.remove(socket);
                    closeQuietly(socket);
                }
            } catch (IOException e) {
                break;
            }
        }
    }

    @Override
    public void close() throws IOException {
        Thread thread;
        synchronized (this) {
            running = false;
            if (listener != null) listener.close();
            thread = dispatcher;
        }
        try {
            if (thread != null) thread.join(5000);
            for (Socket socket : clients) closeQuietly(socket);
            workers.shutdownNow();
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IOException("TCP workers did not stop");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted closing server");
        }
    }

    private static void closeQuietly(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }
}
