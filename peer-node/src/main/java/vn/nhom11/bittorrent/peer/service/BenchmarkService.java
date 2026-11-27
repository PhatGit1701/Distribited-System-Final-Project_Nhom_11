package vn.nhom11.bittorrent.peer.service;

import org.springframework.stereotype.Service;
import vn.nhom11.bittorrent.peer.client.HttpTrackerClient;
import vn.nhom11.bittorrent.peer.client.TrackerGateway;
import vn.nhom11.bittorrent.peer.dto.BenchmarkReport;
import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import vn.nhom11.bittorrent.peer.model.DownloadSettings;
import vn.nhom11.bittorrent.peer.model.PeerIdentity;
import vn.nhom11.bittorrent.peer.network.BandwidthLimiter;
import vn.nhom11.bittorrent.peer.network.PeerTcpServer;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.shared.exception.AppException;
import vn.nhom11.bittorrent.shared.exception.ErrorCode;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Evaluates file distribution time across N concurrent downloaders (Kurose & Ross, Chapter 2, Sec. 2.2.3):
 * 1) Traditional Client-Server: 1 central server with upload bandwidth u_s serves full files to N clients.
 * 2) Hybrid P2P (BitTorrent-Lite): 1 initial seeder (u_s) + N leechers (each contributing upload u_i)
 *    exchange verified chunks in parallel while downloading.
 */
@Service
public class BenchmarkService {
    private static final int CHUNK_SIZE = 128 * 1024; // 128 KiB chunks so peers start sharing early
    private final NodeEventHub events;
    private final HttpTrackerClient liveTracker;
    private final PeerIdentity selfIdentity;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile BenchmarkReport lastReport;
    private volatile BenchmarkReport.LiveResult lastLiveResult;

    @org.springframework.beans.factory.annotation.Autowired
    public BenchmarkService(NodeEventHub events, HttpTrackerClient liveTracker, PeerIdentity selfIdentity) {
        this.events = events;
        this.liveTracker = liveTracker;
        this.selfIdentity = selfIdentity;
    }

    public BenchmarkService(NodeEventHub events) {
        this(events, null, null);
    }

    public BenchmarkReport latest() {
        return lastReport;
    }

    public BenchmarkReport.LiveResult latestLive() {
        return lastLiveResult;
    }

    public boolean isRunning() {
        return running.get();
    }

    public BenchmarkReport run(BenchmarkReport.Request request) throws IOException {
        int fileSizeMb = request != null && request.fileSizeMb() != null ? request.fileSizeMb() : 4;
        int uploadMbPerSec = request != null && request.uploadLimitMbPerSec() != null ? request.uploadLimitMbPerSec() : 4;
        List<Integer> counts = (request != null && request.peerCounts() != null && !request.peerCounts().isEmpty())
                ? request.peerCounts()
                : List.of(1, 2, 4, 6);

        if (fileSizeMb < 1 || fileSizeMb > 16)
            throw new AppException(ErrorCode.INVALID_REQUEST, "fileSizeMb must be between 1 and 16 MB");
        if (uploadMbPerSec < 1 || uploadMbPerSec > 32)
            throw new AppException(ErrorCode.INVALID_REQUEST, "uploadLimitMbPerSec must be between 1 and 32 MB/s");
        if (counts.size() > 6 || counts.stream().anyMatch(n -> n == null || n < 1 || n > 10))
            throw new AppException(ErrorCode.INVALID_REQUEST, "peerCounts must contain 1..6 values between 1 and 10");

        if (!running.compareAndSet(false, true))
            throw new AppException(ErrorCode.CONFLICT, "A benchmark is already running");

        Path workspace = Files.createTempDirectory("bt-benchmark-");
        try {
            long fileSizeBytes = fileSizeMb * 1024L * 1024L;
            long uploadBytesPerSec = uploadMbPerSec * 1024L * 1024L;
            byte[] payload = new byte[(int) fileSizeBytes];
            new Random(42).nextBytes(payload);
            Path sampleFile = workspace.resolve("benchmark.bin");
            Files.write(sampleFile, payload);
            String expectedSha256 = Hashing.sha256(payload);

            List<BenchmarkReport.Row> rows = new ArrayList<>();
            for (int n : counts) {
                long csMs = Math.max(1L, measureClientServer(sampleFile, expectedSha256, n, uploadBytesPerSec));
                long p2pMs = Math.max(1L, measureP2PSwarm(workspace, sampleFile, expectedSha256, n, uploadBytesPerSec));
                double csSpeed = round2(fileSizeMb / (csMs / 1000.0));
                double p2pSpeed = round2(fileSizeMb / (p2pMs / 1000.0));
                double speedup = round2((double) csMs / p2pMs);
                rows.add(new BenchmarkReport.Row(n, fileSizeBytes, csMs, csSpeed, p2pMs, p2pSpeed, speedup));
            }

            BenchmarkReport report = new BenchmarkReport(fileSizeMb, CHUNK_SIZE / 1024, uploadMbPerSec, Instant.now(), List.copyOf(rows));
            lastReport = report;
            return report;
        } finally {
            running.set(false);
            deleteDirectoryQuietly(workspace);
        }
    }

    /**
     * Scenario 1: Traditional Client-Server.
     * One central TCP server with total upload bandwidth u_s streams the entire file to N concurrent clients.
     */
    private long measureClientServer(Path sampleFile, String expectedSha256, int clientCount, long uploadBytesPerSec) throws IOException {
        byte[] fileBytes = Files.readAllBytes(sampleFile);
        BandwidthLimiter serverLimiter = new BandwidthLimiter(uploadBytesPerSec);
        ExecutorService serverPool = Executors.newFixedThreadPool(Math.max(4, clientCount));
        ExecutorService clientPool = Executors.newFixedThreadPool(clientCount);

        try (ServerSocket server = new ServerSocket(0, 64, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            Thread acceptor = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        serverPool.execute(() -> streamWholeFile(client, fileBytes, serverLimiter));
                    } catch (IOException e) {
                        break;
                    }
                }
            }, "cs-benchmark-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();

            long started = System.nanoTime();
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < clientCount; i++) {
                futures.add(clientPool.submit(() -> {
                    try (Socket socket = new Socket("127.0.0.1", port);
                         DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()))) {
                        int length = in.readInt();
                        byte[] received = new byte[length];
                        in.readFully(received);
                        if (!Hashing.sha256(received).equals(expectedSha256)) {
                            throw new IOException("Client-Server SHA-256 mismatch");
                        }
                    }
                    return null;
                }));
            }
            waitAll(futures);
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        } finally {
            clientPool.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    private static void streamWholeFile(Socket client, byte[] fileBytes, BandwidthLimiter limiter) {
        try (client; OutputStream out = new BufferedOutputStream(client.getOutputStream());
             DataOutputStream dataOut = new DataOutputStream(out)) {
            dataOut.writeInt(fileBytes.length);
            int offset = 0;
            while (offset < fileBytes.length) {
                int block = Math.min(CHUNK_SIZE, fileBytes.length - offset);
                limiter.acquire(block);
                dataOut.write(fileBytes, offset, block);
                offset += block;
            }
            dataOut.flush();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
        }
    }

    /**
     * Scenario 2: Hybrid P2P Swarm (BitTorrent-Lite).
     * 1 initial Seeder (u_s) + N Leecher/Uploader servents (each with upload capacity u_i).
     * As soon as a peer verifies a chunk, it advertises it to the Tracker and uploads it to other peers.
     */
    private long measureP2PSwarm(Path workspace, Path sampleFile, String expectedSha256, int leecherCount, long uploadBytesPerSec) throws IOException {
        Path runDir = Files.createTempDirectory(workspace, "p2p-n" + leecherCount + "-");
        InMemoryBenchmarkTracker tracker = new InMemoryBenchmarkTracker();
        DownloadSettings settings = new DownloadSettings(
                3000, 10000, Duration.ofMillis(100), Duration.ofMillis(40), Duration.ofSeconds(120));

        List<AutoCloseable> resources = new ArrayList<>();
        ExecutorService leecherPool = Executors.newFixedThreadPool(leecherCount);
        try {
            // 1. Setup Initial Seeder (upload cap = uploadBytesPerSec)
            ChunkStore seederStore = new ChunkStore(runDir.resolve("seeder"));
            resources.add(seederStore);
            var seededFile = seederStore.importSeed(sampleFile, CHUNK_SIZE, "http://localhost:8080");
            TorrentMetadata metadata = seededFile.metadata();
            TitForTatManager seederPolicy = new TitForTatManager(Clock.systemUTC(), new Random(1));
            PeerTcpServer seederServer = new PeerTcpServer(0, seederStore, seederPolicy, new BandwidthLimiter(uploadBytesPerSec));
            seederServer.start();
            resources.add(seederServer);
            PeerIdentity seederId = new PeerIdentity("seeder-0", "seeder-0", "127.0.0.1", seederServer.port());
            tracker.register(metadata, seederId);

            // 2. Setup N Peer Servents (each has both PeerTcpServer uploader + ParallelDownloadManager client)
            List<ParallelDownloadManager> downloaders = new ArrayList<>();
            List<TitForTatManager> peerPolicies = new ArrayList<>();
            int totalChunks = metadata.totalChunks();
            for (int i = 1; i <= leecherCount; i++) {
                String peerName = "peer-" + i;
                ChunkStore peerStore = new ChunkStore(runDir.resolve(peerName));
                resources.add(peerStore);
                // Prepare partial store so incoming peers are unchoked via Tit-for-Tat / Optimistic unchoke
                TitForTatManager peerPolicy = new TitForTatManager(Clock.systemUTC(), new Random(i));
                // Pre-register fellow peers; periodically recalculate every 100ms during fast benchmark so all peers unchoke active contributors
                for (int j = 1; j <= leecherCount; j++) {
                    if (j != i) peerPolicy.recordContribution("peer-" + j, 1024L);
                }
                peerPolicy.recalculate();

                peerPolicies.add(peerPolicy);
                PeerTcpServer peerServer = new PeerTcpServer(0, peerStore, peerPolicy, new BandwidthLimiter(uploadBytesPerSec));
                peerServer.start();
                resources.add(peerServer);

                PeerIdentity identity = new PeerIdentity(peerName, peerName, "127.0.0.1", peerServer.port());
                ParallelDownloadManager downloader = new ParallelDownloadManager(
                        identity, peerStore, tracker, peerPolicy, settings, event -> {});
                downloader.initialRotationOffset(((i - 1) * totalChunks) / Math.max(1, leecherCount));
                resources.add(downloader);
                downloaders.add(downloader);
            }

            // 3. Start all N P2P downloads simultaneously and measure completion time of the entire swarm
            ScheduledExecutorService policyTicker = Executors.newSingleThreadScheduledExecutor();
            policyTicker.scheduleAtFixedRate(() -> peerPolicies.forEach(TitForTatManager::recalculate), 80, 80, TimeUnit.MILLISECONDS);
            long started = System.nanoTime();
            try {
                List<Future<Void>> futures = new ArrayList<>();
                for (ParallelDownloadManager downloader : downloaders) {
                    futures.add(leecherPool.submit(() -> {
                        Path result = downloader.download(metadata.fileId());
                        if (!Hashing.sha256(Files.readAllBytes(result)).equals(expectedSha256)) {
                            throw new IOException("P2P SHA-256 mismatch");
                        }
                        return null;
                    }));
                }
                waitAll(futures);
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            } finally {
                policyTicker.shutdownNow();
            }
        } finally {
            leecherPool.shutdownNow();
            for (int i = resources.size() - 1; i >= 0; i--) {
                try { resources.get(i).close(); } catch (Exception ignored) {}
            }
        }
    }

    private static void waitAll(List<Future<Void>> futures) throws IOException {
        for (Future<Void> future : futures) {
            try {
                future.get(120, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Benchmark interrupted");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof IOException io) throw io;
                throw new IOException("Benchmark worker failed: " + e.getCause().getMessage(), e.getCause());
            } catch (TimeoutException e) {
                throw new SocketTimeoutException("Benchmark timed out");
            }
        }
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static void deleteDirectoryQuietly(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    public BenchmarkReport.LiveResult runLiveSwarm(String fileId) throws IOException {
        if (liveTracker == null || selfIdentity == null)
            throw new AppException(ErrorCode.INTERNAL_ERROR, "Live tracker client is not configured");
        if (!running.compareAndSet(false, true))
            throw new AppException(ErrorCode.CONFLICT, "A benchmark is already running");

        Path workspace = Files.createTempDirectory("bt-live-bench-");
        try {
            TorrentMetadata metadata = liveTracker.metadata(fileId);
            List<PeerNodeInfo> remotePeers = liveTracker.swarm(fileId).stream()
                    .filter(p -> !p.peerId().equals(selfIdentity.peerId()))
                    .toList();
            List<PeerNodeInfo> fullSeeders = remotePeers.stream()
                    .filter(p -> p.availableChunks().size() == metadata.totalChunks())
                    .toList();
            if (remotePeers.isEmpty() || fullSeeders.isEmpty()) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Need at least 1 other online peer holding the complete file to benchmark (excluding this node)");
            }

            PeerNodeInfo singlePeer = fullSeeders.getFirst();
            DownloadSettings settings = DownloadSettings.defaults();

            // Pass 1: Single-source download (1 peer only, like 1 central server)
            long singleMs;
            try (ChunkStore singleStore = new ChunkStore(workspace.resolve("single"));
                 ParallelDownloadManager singleDl = new ParallelDownloadManager(
                         new PeerIdentity("bench-1src", selfIdentity.username(), selfIdentity.ipAddress(), selfIdentity.tcpPort()),
                         singleStore, fixedTracker(metadata, List.of(singlePeer)),
                         new TitForTatManager(Clock.systemUTC(), new Random(1)), settings, e -> {})) {
                long t0 = System.nanoTime();
                singleDl.download(fileId);
                singleMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
            }

            // Pass 2: Multi-peer parallel P2P download across ALL live peers currently running
            long multiMs;
            Map<String, Integer> chunksPerPeer = new LinkedHashMap<>();
            try (ChunkStore multiStore = new ChunkStore(workspace.resolve("multi"));
                 ParallelDownloadManager multiDl = new ParallelDownloadManager(
                         new PeerIdentity("bench-p2p", selfIdentity.username(), selfIdentity.ipAddress(), selfIdentity.tcpPort()),
                         multiStore, fixedTracker(metadata, remotePeers),
                         new TitForTatManager(Clock.systemUTC(), new Random(2)), settings, e -> {})) {
                long t0 = System.nanoTime();
                multiDl.download(fileId);
                multiMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
                for (var state : multiDl.states()) {
                    String who = (state.sourceUsername() != null ? state.sourceUsername() : state.sourcePeerId())
                            + " (" + state.sourceEndpoint() + ")";
                    chunksPerPeer.merge(who, 1, Integer::sum);
                }
            }

            double mb = metadata.fileSize() / (1024.0 * 1024.0);
            double singleSpeed = round2(mb / (singleMs / 1000.0));
            double multiSpeed = round2(mb / (multiMs / 1000.0));
            double speedup = round2((double) singleMs / multiMs);
            String singleLabel = (singlePeer.username() != null ? singlePeer.username() : singlePeer.peerId())
                    + " (" + singlePeer.ipAddress() + ":" + singlePeer.tcpPort() + ")";

            var result = new BenchmarkReport.LiveResult(
                    fileId, metadata.fileName(), metadata.fileSize(), metadata.totalChunks(),
                    remotePeers.size(), singleLabel, singleMs, singleSpeed, multiMs, multiSpeed,
                    speedup, chunksPerPeer, Instant.now());
            lastLiveResult = result;
            return result;
        } finally {
            running.set(false);
            deleteDirectoryQuietly(workspace);
        }
    }

    private static TrackerGateway fixedTracker(TorrentMetadata metadata, List<PeerNodeInfo> peers) {
        return new TrackerGateway() {
            @Override public TorrentMetadata metadata(String fileId) { return metadata; }
            @Override public List<PeerNodeInfo> swarm(String fileId) { return peers; }
            @Override public void heartbeat(HeartbeatRequest request) {}
            @Override public void register(TorrentMetadata m, PeerIdentity id) {}
        };
    }

    /** Lightweight in-process TrackerGateway used during isolated benchmark runs. */
    private static final class InMemoryBenchmarkTracker implements TrackerGateway {
        private volatile TorrentMetadata metadata;
        private final ConcurrentHashMap<String, PeerNodeInfo> swarm = new ConcurrentHashMap<>();

        @Override
        public TorrentMetadata metadata(String fileId) {
            return metadata;
        }

        @Override
        public List<PeerNodeInfo> swarm(String fileId) {
            return List.copyOf(swarm.values());
        }

        @Override
        public void heartbeat(HeartbeatRequest r) {
            if ("stopped".equals(r.event())) {
                swarm.remove(r.peerId());
            } else {
                swarm.put(r.peerId(), new PeerNodeInfo(
                        r.peerId(), r.username(), r.ipAddress(), r.tcpPort(), r.availableChunks(), Instant.now()));
            }
        }

        @Override
        public void register(TorrentMetadata m, PeerIdentity id) {
            this.metadata = m;
            Set<Integer> all = new HashSet<>();
            for (int i = 0; i < m.totalChunks(); i++) all.add(i);
            swarm.put(id.peerId(), new PeerNodeInfo(id.peerId(), id.username(), id.ipAddress(), id.tcpPort(), all, Instant.now()));
        }
    }
}
