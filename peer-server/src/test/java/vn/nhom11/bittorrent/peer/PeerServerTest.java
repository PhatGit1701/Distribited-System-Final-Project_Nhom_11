package vn.nhom11.bittorrent.peer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.shared.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class PeerServerTest {
    @TempDir Path temp;

    @Test void storeVerifiesAndResumesChunks() throws Exception {
        Path source = temp.resolve("sample.bin");
        Files.write(source, new byte[]{1,2,3,4,5});
        var metadata = TorrentGenerator.generate(source, 3, "http://localhost:8080");
        var seed = ChunkStore.seed(metadata, source);
        assertTrue(seed.isComplete());
        assertArrayEquals(new byte[]{4,5}, seed.readChunk(1));
        var store = ChunkStore.open(metadata, temp.resolve("chunks"));
        assertFalse(store.hasVerifiedChunk(0));
        assertThrows(IOException.class, () -> store.commitVerifiedChunk(0, new byte[]{1,2,9}));
        store.commitVerifiedChunk(1, new byte[]{4,5});
        var reopened = ChunkStore.open(metadata, temp.resolve("chunks"));
        assertEquals(Set.of(1), reopened.availableChunks());
        assertArrayEquals(new byte[]{4,5}, reopened.readChunk(1));
        Files.write(source, new byte[]{9,2,3,4,5});
        assertThrows(IOException.class, () -> seed.readChunk(0));
        assertFalse(seed.hasVerifiedChunk(0));
    }

    @Test void servesConcurrentRequestsAndRejectsMissingChunks() throws Exception {
        Path source = temp.resolve("data.bin");
        Files.write(source, new byte[]{1,2,3,4,5});
        var metadata = TorrentGenerator.generate(source, 3, "http://localhost:8080");
        var store = ChunkStore.seed(metadata, source);
        var policy = new UploadPolicy(2, Duration.ofSeconds(10), Clock.systemUTC());
        try (var server = new PeerServer(0, store, policy, 4, 8);
             var executor = Executors.newFixedThreadPool(4)) {
            server.start();
            List<Future<byte[]>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                results.add(executor.submit(() -> {
                    try (Socket socket = new Socket("127.0.0.1", server.port())) {
                        socket.setSoTimeout(5000);
                        var out = new DataOutputStream(socket.getOutputStream());
                        var in = new DataInputStream(socket.getInputStream());
                        WireCodec.writeRequest(out, new WireCodec.Handshake("same-peer", "test", 1234, metadata.fileId()));
                        WireCodec.writeRequest(out, new WireCodec.ChunkRequest(metadata.fileId(), 1));
                        out.flush();
                        var response = WireCodec.readResponse(in);
                        assertEquals(WireProtocol.OK_DATA, response.status());
                        WireCodec.writeRequest(out, new WireCodec.ChunkRequest(metadata.fileId(), 20));
                        out.flush();
                        assertEquals(WireProtocol.CHUNK_NOT_FOUND, WireCodec.readResponse(in).status());
                        return response.data();
                    }
                }));
            }
            for (var result : results) assertArrayEquals(new byte[]{4,5}, result.get(10, TimeUnit.SECONDS));
        }
    }

    @Test void ranksVerifiedContributionsAndRotatesOptimisticSlot() {
        var clock = new MutableClock();
        var policy = new UploadPolicy(1, Duration.ofSeconds(10), clock);
        assertTrue(policy.canUpload("a", false));
        assertTrue(policy.canUpload("b", false));
        assertFalse(policy.canUpload("c", false));
        policy.recordVerifiedDownload("c", 1000);
        clock.advance();
        assertTrue(policy.canUpload("c", false));
        assertEquals(2, policy.slots().size());
        clock.advance();
        assertTrue(policy.canUpload("c", true));
        assertEquals(2, policy.slots().size());
    }

    @Test void servesOnlyVerifiedChunksAndChokesBeyondAvailableSlots() throws Exception {
        Path source = temp.resolve("partial.bin");
        Files.write(source, new byte[]{1,2,3,4});
        var metadata = TorrentGenerator.generate(source, 2, "http://localhost:8080");
        var store = ChunkStore.open(metadata, temp.resolve("partial"));
        store.commitVerifiedChunk(0, new byte[]{1,2});
        var policy = new UploadPolicy(1, Duration.ofSeconds(10), Clock.systemUTC());
        List<Socket> clients = new ArrayList<>();
        try (var server = new PeerServer(0, store, policy, 4, 8)) {
            server.start();
            try {
                for (int i = 0; i < 3; i++) {
                    Socket socket = new Socket("127.0.0.1", server.port());
                    clients.add(socket);
                    socket.setSoTimeout(5000);
                    var out = new DataOutputStream(socket.getOutputStream());
                    var in = new DataInputStream(socket.getInputStream());
                    WireCodec.writeRequest(out, new WireCodec.Handshake("peer" + i, "test", 1234, metadata.fileId()));
                    WireCodec.writeRequest(out, new WireCodec.ChunkRequest(metadata.fileId(), 0));
                    out.flush();
                    assertEquals(i < 2 ? WireProtocol.OK_DATA : WireProtocol.CHOKED, WireCodec.readResponse(in).status());
                    WireCodec.writeRequest(out, new WireCodec.ChunkRequest(metadata.fileId(), 1));
                    out.flush();
                    assertEquals(WireProtocol.CHUNK_NOT_FOUND, WireCodec.readResponse(in).status());
                }
                assertEquals(2L, server.uploadedBytes().get("peer0"));
            } finally {
                for (Socket socket : clients) socket.close();
            }
        }
    }

    static final class MutableClock extends Clock {
        private Instant now = Instant.EPOCH;
        void advance() { now = now.plusSeconds(10); }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }
}
