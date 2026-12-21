package vn.nhom11.bittorrent.peer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.shared.HeartbeatRequest;
import vn.nhom11.bittorrent.shared.TorrentGenerator;
import vn.nhom11.bittorrent.shared.TorrentMetadata;
import vn.nhom11.bittorrent.shared.WireCodec;
import vn.nhom11.bittorrent.shared.WireProtocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class TrackerAnnouncerAndDispatcherTest {
    @TempDir Path temp;

    @Test
    void peerServerEnforcesHandshakeProtocolAndReleasesSlotOnDisconnect() throws Exception {
        Path source = temp.resolve("video.bin");
        Files.write(source, new byte[]{10, 20, 30, 40, 50, 60});
        var metadata = TorrentGenerator.generate(source, 3, "http://localhost:8080");
        var partialStore = ChunkStore.open(metadata, temp.resolve("partial-store"));
        partialStore.commitVerifiedChunk(0, new byte[]{10, 20, 30});

        // 1 preferred slot + 1 optimistic slot = max 2 concurrent unchoked peers on incomplete store
        var policy = new UploadPolicy(1, Duration.ofSeconds(30), Clock.systemUTC());
        try (var server = new PeerServer(0, partialStore, policy, 4, 8)) {
            server.start();

            // 1. Sending ChunkRequest without Handshake first must return ERROR
            try (Socket raw = new Socket("127.0.0.1", server.port())) {
                raw.setSoTimeout(3000);
                var out = new DataOutputStream(raw.getOutputStream());
                var in = new DataInputStream(raw.getInputStream());
                WireCodec.writeRequest(out, new WireCodec.ChunkRequest(metadata.fileId(), 0));
                out.flush();
                assertEquals(WireProtocol.ERROR, WireCodec.readResponse(in).status());
            }

            // 2. Handshake with wrong fileId must return CHUNK_NOT_FOUND
            String otherFileId = "f".repeat(64);
            try (Socket wrongFile = new Socket("127.0.0.1", server.port())) {
                wrongFile.setSoTimeout(3000);
                var out = new DataOutputStream(wrongFile.getOutputStream());
                var in = new DataInputStream(wrongFile.getInputStream());
                WireCodec.writeRequest(out, new WireCodec.Handshake("peer-x", "x", 6889, otherFileId));
                out.flush();
                assertEquals(WireProtocol.CHUNK_NOT_FOUND, WireCodec.readResponse(in).status());
            }

            // 3. Open 2 peers occupying the 2 slots; when peer-a disconnects, peer-c gets the freed slot
            Socket s1 = new Socket("127.0.0.1", server.port());
            Socket s2 = new Socket("127.0.0.1", server.port());
            try {
                s1.setSoTimeout(3000);
                s2.setSoTimeout(3000);
                var out1 = new DataOutputStream(s1.getOutputStream());
                var in1 = new DataInputStream(s1.getInputStream());
                WireCodec.writeRequest(out1, new WireCodec.Handshake("peer-a", "a", 6891, metadata.fileId()));
                WireCodec.writeRequest(out1, new WireCodec.ChunkRequest(metadata.fileId(), 0));
                out1.flush();
                assertEquals(WireProtocol.OK_DATA, WireCodec.readResponse(in1).status());

                var out2 = new DataOutputStream(s2.getOutputStream());
                var in2 = new DataInputStream(s2.getInputStream());
                WireCodec.writeRequest(out2, new WireCodec.Handshake("peer-b", "b", 6892, metadata.fileId()));
                WireCodec.writeRequest(out2, new WireCodec.ChunkRequest(metadata.fileId(), 0));
                out2.flush();
                assertEquals(WireProtocol.OK_DATA, WireCodec.readResponse(in2).status());

                // Close s1 so server worker exits and invokes policy.disconnected("peer-a")
                s1.close();
                long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                while (policy.slots().contains("peer-a") && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertFalse(policy.slots().contains("peer-a"));

                try (Socket s3 = new Socket("127.0.0.1", server.port())) {
                    s3.setSoTimeout(3000);
                    var out3 = new DataOutputStream(s3.getOutputStream());
                    var in3 = new DataInputStream(s3.getInputStream());
                    WireCodec.writeRequest(out3, new WireCodec.Handshake("peer-c", "c", 6893, metadata.fileId()));
                    WireCodec.writeRequest(out3, new WireCodec.ChunkRequest(metadata.fileId(), 0));
                    out3.flush();
                    assertEquals(WireProtocol.OK_DATA, WireCodec.readResponse(in3).status());
                }
            } finally {
                s1.close();
                s2.close();
            }
        }
    }

    @Test
    void dispatcherRejectsOverflowWhenWorkerPoolAndQueueAreFullAndRecovers() throws Exception {
        Path source = temp.resolve("bounded.bin");
        Files.write(source, new byte[]{1, 2, 3, 4});
        var metadata = TorrentGenerator.generate(source, 2, "http://localhost:8080");
        var store = ChunkStore.seed(metadata, source);
        var policy = new UploadPolicy(4, Duration.ofSeconds(10), Clock.systemUTC());

        // 1 worker + 1 queued connection = capacity 2; 3rd concurrent idle socket must be rejected/closed
        List<Socket> held = new ArrayList<>();
        try (var server = new PeerServer(0, store, policy, 1, 1)) {
            server.start();
            Socket activeWorkerSocket = new Socket("127.0.0.1", server.port());
            held.add(activeWorkerSocket);
            var outActive = new DataOutputStream(activeWorkerSocket.getOutputStream());
            var inActive = new DataInputStream(activeWorkerSocket.getInputStream());
            WireCodec.writeRequest(outActive, new WireCodec.Handshake("p-active", "a", 6801, metadata.fileId()));
            WireCodec.writeRequest(outActive, new WireCodec.ChunkRequest(metadata.fileId(), 0));
            outActive.flush();
            assertEquals(WireProtocol.OK_DATA, WireCodec.readResponse(inActive).status());
            // Keep activeWorkerSocket open so the single worker stays occupied in while(running) readRequest!

            Socket queuedSocket = new Socket("127.0.0.1", server.port());
            held.add(queuedSocket);
            Thread.sleep(80); // Allow dispatcher to place queuedSocket into the size-1 ArrayBlockingQueue

            // 3rd socket exceeds (1 worker + 1 queue) -> dispatcher catches RejectedExecutionException and closes it
            try (Socket overflow = new Socket("127.0.0.1", server.port())) {
                overflow.setSoTimeout(2000);
                var outOverflow = new DataOutputStream(overflow.getOutputStream());
                var inOverflow = new DataInputStream(overflow.getInputStream());
                assertThrows(IOException.class, () -> {
                    WireCodec.writeRequest(outOverflow, new WireCodec.Handshake("p-over", "o", 6803, metadata.fileId()));
                    WireCodec.writeRequest(outOverflow, new WireCodec.ChunkRequest(metadata.fileId(), 0));
                    outOverflow.flush();
                    WireCodec.readResponse(inOverflow);
                });
            }

            // Release held connections -> server immediately recovers and serves new client
            activeWorkerSocket.close();
            queuedSocket.close();
            Thread.sleep(80);

            try (Socket recovered = new Socket("127.0.0.1", server.port())) {
                recovered.setSoTimeout(3000);
                var outRec = new DataOutputStream(recovered.getOutputStream());
                var inRec = new DataInputStream(recovered.getInputStream());
                WireCodec.writeRequest(outRec, new WireCodec.Handshake("p-rec", "r", 6804, metadata.fileId()));
                WireCodec.writeRequest(outRec, new WireCodec.ChunkRequest(metadata.fileId(), 1));
                outRec.flush();
                var resp = WireCodec.readResponse(inRec);
                assertEquals(WireProtocol.OK_DATA, resp.status());
                assertArrayEquals(new byte[]{3, 4}, resp.data());
            }
        } finally {
            for (Socket s : held) {
                try { s.close(); } catch (IOException ignored) {}
            }
        }
    }

    @Test
    void trackerAnnouncerRegistersCompleteSeedSendsStartedForPartialAndStoppedOnClose() throws Exception {
        var json = new ObjectMapper().findAndRegisterModules();
        List<TorrentMetadata> registrations = new CopyOnWriteArrayList<>();
        List<HeartbeatRequest> heartbeats = new CopyOnWriteArrayList<>();

        HttpServer tracker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tracker.createContext("/api/tracker/torrents", exchange -> {
            try (exchange) {
                registrations.add(json.readValue(exchange.getRequestBody(), TorrentMetadata.class));
                exchange.sendResponseHeaders(201, -1);
            }
        });
        tracker.createContext("/api/tracker/heartbeat", exchange -> {
            try (exchange) {
                heartbeats.add(json.readValue(exchange.getRequestBody(), HeartbeatRequest.class));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        tracker.start();

        try {
            String trackerUrl = "http://127.0.0.1:" + tracker.getAddress().getPort();
            Path source = temp.resolve("announce.bin");
            Files.write(source, new byte[]{1, 2, 3, 4, 5});
            var metadata = TorrentGenerator.generate(source, 3, trackerUrl);

            // 1. Complete seed registers via POST /api/tracker/torrents, then sends "stopped" on close()
            var seedStore = ChunkStore.seed(metadata, source);
            try (var announcer = new TrackerAnnouncer(seedStore, trackerUrl, "seed-1", "alice", "127.0.0.1", 6881)) {
                announcer.start();
                assertEquals(1, registrations.size());
                assertEquals(metadata.fileId(), registrations.getFirst().fileId());
            }
            assertEquals(1, heartbeats.size());
            assertEquals("stopped", heartbeats.getFirst().event());

            // 2. Partial store announces via POST /api/tracker/heartbeat with "started" + verified bitfield
            var partialStore = ChunkStore.open(metadata, temp.resolve("partial-announcer"));
            partialStore.commitVerifiedChunk(1, new byte[]{4, 5});
            try (var announcer = new TrackerAnnouncer(partialStore, trackerUrl, "leech-2", "bob", "127.0.0.1", 6882)) {
                announcer.start();
                assertEquals(2, heartbeats.size());
                assertEquals("started", heartbeats.get(1).event());
                assertEquals(Set.of(1), heartbeats.get(1).availableChunks());
            }
            assertEquals(3, heartbeats.size());
            assertEquals("stopped", heartbeats.get(2).event());
        } finally {
            tracker.stop(0);
        }
    }
}
