package vn.nhom11.bittorrent.peer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.peer.client.HttpTrackerClient;
import vn.nhom11.bittorrent.peer.model.ChunkDownloadState;
import vn.nhom11.bittorrent.peer.model.DownloadSettings;
import vn.nhom11.bittorrent.peer.model.PeerIdentity;
import vn.nhom11.bittorrent.peer.network.PeerTcpServer;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.peer.service.ParallelDownloadManager;
import vn.nhom11.bittorrent.peer.service.TitForTatManager;
import vn.nhom11.bittorrent.shared.*;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full System End-to-End Integration Tests verifying Student 1 (HTTP Tracker REST protocol),
 * Student 2 (Multithreaded PeerTcpServer + TitForTatManager + ChunkStore), and
 * Student 3 (HttpTrackerClient + ParallelDownloadManager + SHA-256 verification + Failover)
 * working together over real HTTP and TCP sockets.
 */
@Timeout(30)
class EndToEndSwarmCollaborationTest {
    @TempDir Path temp;

    /** Lightweight HTTP Tracker server implementing the exact Student 1 REST contract over real HTTP. */
    static final class EmbeddedHttpTracker implements AutoCloseable {
        private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        private final ConcurrentHashMap<String, TorrentMetadata> torrents = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, ConcurrentHashMap<String, PeerNodeInfo>> swarms = new ConcurrentHashMap<>();
        private final HttpServer server;

        EmbeddedHttpTracker() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/api/tracker/torrents", this::handleTorrents);
            server.createContext("/api/tracker/heartbeat", this::handleHeartbeat);
            server.createContext("/api/tracker/swarm/", this::handleSwarm);
            server.createContext("/api/tracker/availability/", this::handleAvailability);
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        List<PeerNodeInfo> activeSwarm(String fileId) {
            var map = swarms.get(fileId);
            return map == null ? List.of() : List.copyOf(map.values());
        }

        private void handleTorrents(HttpExchange ex) throws IOException {
            try (ex) {
                String path = ex.getRequestURI().getPath();
                if ("POST".equals(ex.getRequestMethod()) && "/api/tracker/torrents".equals(path)) {
                    TorrentMetadata meta = json.readValue(ex.getRequestBody(), TorrentMetadata.class);
                    Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
                    torrents.put(meta.fileId(), meta);
                    Set<Integer> all = IntStream.range(0, meta.totalChunks()).boxed().collect(Collectors.toSet());
                    String peerId = q.get("peerId");
                    String user = q.getOrDefault("username", peerId);
                    swarms.computeIfAbsent(meta.fileId(), k -> new ConcurrentHashMap<>())
                            .put(peerId, new PeerNodeInfo(peerId, user, q.get("ipAddress"),
                                    Integer.parseInt(q.get("tcpPort")), all, Instant.now()));
                    respondJson(ex, 201, meta);
                } else if ("GET".equals(ex.getRequestMethod()) && "/api/tracker/torrents".equals(path)) {
                    respondJson(ex, 200, List.copyOf(torrents.values()));
                } else if ("GET".equals(ex.getRequestMethod()) && path.startsWith("/api/tracker/torrents/")) {
                    String fileId = path.substring("/api/tracker/torrents/".length());
                    TorrentMetadata meta = torrents.get(fileId);
                    if (meta == null) respondJson(ex, 404, Map.of("code", "TORRENT_NOT_FOUND", "message", "Not found"));
                    else respondJson(ex, 200, meta);
                }
            }
        }

        private void handleHeartbeat(HttpExchange ex) throws IOException {
            try (ex) {
                HeartbeatRequest r = json.readValue(ex.getRequestBody(), HeartbeatRequest.class);
                if (!torrents.containsKey(r.fileId())) {
                    respondJson(ex, 404, Map.of("code", "TORRENT_NOT_FOUND", "message", "Not found"));
                    return;
                }
                var swarm = swarms.computeIfAbsent(r.fileId(), k -> new ConcurrentHashMap<>());
                PeerNodeInfo info = new PeerNodeInfo(r.peerId(), r.username(), r.ipAddress(), r.tcpPort(),
                        r.availableChunks(), Instant.now());
                if ("stopped".equals(r.event())) swarm.remove(r.peerId());
                else swarm.put(r.peerId(), info);
                respondJson(ex, 200, info);
            }
        }

        private void handleSwarm(HttpExchange ex) throws IOException {
            try (ex) {
                String fileId = ex.getRequestURI().getPath().substring("/api/tracker/swarm/".length());
                respondJson(ex, 200, activeSwarm(fileId));
            }
        }

        private void handleAvailability(HttpExchange ex) throws IOException {
            try (ex) {
                String fileId = ex.getRequestURI().getPath().substring("/api/tracker/availability/".length());
                TorrentMetadata meta = torrents.get(fileId);
                int[] counts = new int[meta.totalChunks()];
                for (PeerNodeInfo p : activeSwarm(fileId)) {
                    for (int idx : p.availableChunks()) counts[idx]++;
                }
                List<Integer> avail = new ArrayList<>();
                List<Integer> unavail = new ArrayList<>();
                for (int i = 0; i < counts.length; i++) {
                    avail.add(counts[i]);
                    if (counts[i] == 0) unavail.add(i);
                }
                respondJson(ex, 200, new SwarmAvailability(fileId, avail, unavail));
            }
        }

        private void respondJson(HttpExchange ex, int status, Object body) throws IOException {
            byte[] bytes = json.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
        }

        private static Map<String, String> parseQuery(String raw) {
            Map<String, String> res = new HashMap<>();
            if (raw == null || raw.isBlank()) return res;
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    res.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
            return res;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Test
    void fourPeerSwarmCollaboratesOverHttpTrackerAndTcpWithSha256Integrity() throws Exception {
        // 15 chunks (14 * 4096 + 1337 bytes) to exercise multi-chunk parallel reassembly + short final chunk
        byte[] original = new byte[14 * 4096 + 1337];
        new Random(2026).nextBytes(original);
        String expectedSha256 = Hashing.sha256(original);
        Path sourceFile = temp.resolve("distributed-lecture.pdf");
        Files.write(sourceFile, original);

        List<AutoCloseable> resources = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (var tracker = new EmbeddedHttpTracker()) {
            DownloadSettings fastSettings = new DownloadSettings(
                    3000, 5000, Duration.ofMillis(150), Duration.ofMillis(60), Duration.ofSeconds(15));

            // Peer 1: Initial Seeder
            var store1 = new ChunkStore(temp.resolve("peer-1"));
            resources.add(store1);
            var policy1 = new TitForTatManager(Clock.systemUTC(), new Random(1));
            var uploadedByPeer = new ConcurrentHashMap<String, AtomicInteger>();
            var server1 = new PeerTcpServer(0, store1, policy1, null,
                    (f, idx, b, remote, addr) -> uploadedByPeer.computeIfAbsent("peer-1", k -> new AtomicInteger()).incrementAndGet());
            server1.start();
            resources.add(server1);
            var id1 = new PeerIdentity("peer-1", "alice", "127.0.0.1", server1.port());
            var client1 = new HttpTrackerClient(tracker.url());
            resources.add(client1);

            var seeded = store1.importSeed(sourceFile, 4096, tracker.url());
            client1.register(seeded.metadata(), id1);
            String fileId = seeded.metadata().fileId();
            assertEquals(15, seeded.metadata().totalChunks());

            // Peers 2, 3, 4: Concurrent Servents (Leecher + Uploader simultaneously)
            List<ParallelDownloadManager> downloaders = new ArrayList<>();
            for (int i = 2; i <= 4; i++) {
                String name = "peer-" + i;
                var store = new ChunkStore(temp.resolve(name));
                resources.add(store);
                var policy = new TitForTatManager(Clock.systemUTC(), new Random(i));
                for (int j = 2; j <= 4; j++) {
                    if (j != i) policy.recordContribution("peer-" + j, 1024);
                }
                policy.recalculate();

                var server = new PeerTcpServer(0, store, policy, null,
                        (f, idx, b, remote, addr) -> uploadedByPeer.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet());
                server.start();
                resources.add(server);

                var id = new PeerIdentity(name, name, "127.0.0.1", server.port());
                var client = new HttpTrackerClient(tracker.url());
                resources.add(client);

                var mgr = new ParallelDownloadManager(id, store, client, policy, fastSettings, e -> {});
                mgr.initialRotationOffset(((i - 2) * 15) / 3);
                resources.add(mgr);
                downloaders.add(mgr);
            }

            // Launch all 3 downloads concurrently
            List<Future<Path>> futures = new ArrayList<>();
            for (var mgr : downloaders) {
                futures.add(pool.submit(() -> mgr.download(fileId)));
            }

            for (Future<Path> future : futures) {
                Path assembled = future.get(15, TimeUnit.SECONDS);
                byte[] bytes = Files.readAllBytes(assembled);
                assertArrayEquals(original, bytes);
                assertEquals(expectedSha256, Hashing.sha256(bytes));
            }

            // All 4 peers (seeder + 3 servents) must now hold 100% of chunks on the Tracker
            var finalSwarm = tracker.activeSwarm(fileId);
            assertEquals(4, finalSwarm.size());
            for (PeerNodeInfo info : finalSwarm) {
                assertEquals(15, info.availableChunks().size(), "Every peer in swarm must advertise all 15 chunks");
            }
        } finally {
            pool.shutdownNow();
            for (int i = resources.size() - 1; i >= 0; i--) {
                try { resources.get(i).close(); } catch (Exception ignored) {}
            }
        }
    }

    @Test
    void recoversFromCorruptRoguePeerAndAbruptSeederDisconnectOverRealHttpAndTcp() throws Exception {
        byte[] original = new byte[6 * 2048 + 511];
        new Random(99).nextBytes(original);
        Path sourceFile = temp.resolve("resilient.bin");
        Files.write(sourceFile, original);

        try (var tracker = new EmbeddedHttpTracker();
             var rogueSocket = new ServerSocket(0, 16, InetSocketAddress.createUnresolved("127.0.0.1", 0).getAddress() != null
                     ? java.net.InetAddress.getLoopbackAddress() : null)) {

            // Backup Seeder (reliable, holds all 7 chunks)
            try (var backupStore = new ChunkStore(temp.resolve("backup"));
                 var dyingStore = new ChunkStore(temp.resolve("dying"));
                 var leecherStore = new ChunkStore(temp.resolve("leecher"));
                 var backupClient = new HttpTrackerClient(tracker.url());
                 var dyingClient = new HttpTrackerClient(tracker.url());
                 var leecherClient = new HttpTrackerClient(tracker.url())) {

                var backupPolicy = new TitForTatManager(Clock.systemUTC(), new Random(1));
                var dyingPolicy = new TitForTatManager(Clock.systemUTC(), new Random(2));

                try (var backupServer = new PeerTcpServer(0, backupStore, backupPolicy)) {
                    backupServer.start();
                    var seeded = backupStore.importSeed(sourceFile, 2048, tracker.url());
                    TorrentMetadata metadata = seeded.metadata();
                    backupClient.register(metadata, new PeerIdentity("z-backup", "backup", "127.0.0.1", backupServer.port()));

                    // Dying Seeder: closes immediately after serving 1 chunk!
                    AtomicInteger dyingServed = new AtomicInteger();
                    var dyingServer = new PeerTcpServer(0, dyingStore, dyingPolicy);
                    dyingServer.start();
                    dyingStore.importSeed(sourceFile, 2048, tracker.url());
                    dyingClient.register(metadata, new PeerIdentity("b-dying", "dying", "127.0.0.1", dyingServer.port()));

                    // Rogue Peer: accepts TCP handshake & request, then sends corrupted payload bytes (bad SHA-256)
                    Thread rogueThread = new Thread(() -> {
                        while (!rogueSocket.isClosed()) {
                            try (Socket s = rogueSocket.accept()) {
                                var in = new DataInputStream(s.getInputStream());
                                var out = new DataOutputStream(s.getOutputStream());
                                WireCodec.readRequest(in); // Handshake
                                var req = (WireCodec.ChunkRequest) WireCodec.readRequest(in);
                                byte[] garbage = new byte[metadata.chunkLength(req.chunkIndex())];
                                Arrays.fill(garbage, (byte) 0xEE);
                                WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.OK_DATA, req.chunkIndex(), garbage));
                                out.flush();
                            } catch (IOException ignored) {
                                break;
                            }
                        }
                    }, "rogue-corrupt-peer");
                    rogueThread.setDaemon(true);
                    rogueThread.start();

                    // Register rogue peer on Tracker claiming it holds chunk 0
                    leecherClient.heartbeat(new HeartbeatRequest(
                            "a-rogue", "rogue", "127.0.0.1", rogueSocket.getLocalPort(),
                            metadata.fileId(), Set.of(0), "started"));

                    List<ChunkDownloadState> observedEvents = new CopyOnWriteArrayList<>();
                    var settings = new DownloadSettings(1500, 2000, Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofSeconds(15));
                    var leecherId = new PeerIdentity("leecher-x", "carol", "127.0.0.1", 6999);

                    try (var downloader = new ParallelDownloadManager(
                            leecherId, leecherStore, leecherClient,
                            new TitForTatManager(Clock.systemUTC(), new Random(3)), settings, event -> {
                                observedEvents.add(event);
                                if ("b-dying".equals(event.sourcePeerId()) && dyingServed.incrementAndGet() == 1) {
                                    try { dyingServer.close(); } catch (IOException ignored) {}
                                }
                            })) {
                        Path result = downloader.download(metadata.fileId());
                        assertArrayEquals(original, Files.readAllBytes(result));
                    } finally {
                        try { dyingServer.close(); } catch (IOException ignored) {}
                    }

                    // Verify failover was triggered and recorded cleanly
                    assertTrue(observedEvents.stream().anyMatch(e -> e.status() == ChunkDownloadState.Status.FAILED_RETRYING),
                            "Corrupt/disconnected peers must trigger FAILED_RETRYING failover");
                    assertEquals(7, leecherStore.get(metadata.fileId()).availableChunks().size());
                }
            }
        }
    }
}
