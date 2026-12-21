package vn.nhom11.bittorrent.tracker;

import org.junit.jupiter.api.Test;
import vn.nhom11.bittorrent.shared.Hashing;
import vn.nhom11.bittorrent.shared.HeartbeatRequest;
import vn.nhom11.bittorrent.shared.TorrentMetadata;
import vn.nhom11.bittorrent.shared.exception.AppException;
import vn.nhom11.bittorrent.tracker.service.TrackerObservability;
import vn.nhom11.bittorrent.tracker.service.TrackerService;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TrackerSwarmLifecycleTest {
    static final class SteppedClock extends Clock {
        private Instant current = Instant.parse("2026-12-01T08:00:00Z");
        void advanceSeconds(long s) { current = current.plusSeconds(s); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }

    private static TorrentMetadata metadata3Chunks(String fileName) {
        String h0 = Hashing.sha256(new byte[]{1, 2, 3, 4});
        String h1 = Hashing.sha256(new byte[]{5, 6, 7, 8});
        String h2 = Hashing.sha256(new byte[]{9, 10});
        return new TorrentMetadata(
                Hashing.fileId(fileName, 10, 4), fileName, 10, 4, 3,
                List.of(h0, h1, h2), "http://localhost:8080");
    }

    @Test
    void tracksLeecherProgressionToSeederAndUpdatesObservabilitySnapshot() {
        var clock = new SteppedClock();
        var obs = new TrackerObservability(clock);
        var service = new TrackerService(clock, 20L, 5000L, obs);
        var meta = metadata3Chunks("dataset.tar");

        // 1. Seeder registers full file (3/3 chunks)
        service.register(meta, "seeder-1", "alice", "127.0.0.1", 6881);
        var snap1 = service.statusSnapshot();
        assertEquals(1, snap1.metrics().totalTorrents());
        assertEquals(1, snap1.torrents().getFirst().seederCount());
        assertEquals(0, snap1.torrents().getFirst().leecherCount());

        // 2. Leecher joins with 0 chunks, then progressively acquires chunk 0, 1, and completes chunk 2
        clock.advanceSeconds(3);
        service.heartbeat(new HeartbeatRequest("leecher-1", "bob", "127.0.0.1", 6882, meta.fileId(), Set.of(), "started"));
        var snap2 = service.statusSnapshot();
        assertEquals(1, snap2.torrents().getFirst().seederCount());
        assertEquals(1, snap2.torrents().getFirst().leecherCount());
        assertEquals(List.of(1, 1, 1), service.availability(meta.fileId()).availability());

        clock.advanceSeconds(2);
        service.heartbeat(new HeartbeatRequest("leecher-1", "bob", "127.0.0.1", 6882, meta.fileId(), Set.of(0, 1), null));
        assertEquals(List.of(2, 2, 1), service.availability(meta.fileId()).availability());

        clock.advanceSeconds(2);
        service.heartbeat(new HeartbeatRequest("leecher-1", "bob", "127.0.0.1", 6882, meta.fileId(), Set.of(0, 1, 2), "completed"));
        var snap3 = service.statusSnapshot();
        assertEquals(2, snap3.torrents().getFirst().seederCount());
        assertEquals(0, snap3.torrents().getFirst().leecherCount());
        assertEquals(List.of(2, 2, 2), service.availability(meta.fileId()).availability());

        // 3. Original seeder leaves gracefully -> leecher-1 (now a seeder) keeps all chunks available!
        service.heartbeat(new HeartbeatRequest("seeder-1", "alice", "127.0.0.1", 6881, meta.fileId(), Set.of(), "stopped"));
        assertEquals(1, service.swarm(meta.fileId()).size());
        assertEquals("leecher-1", service.swarm(meta.fileId()).getFirst().peerId());
        assertTrue(service.availability(meta.fileId()).unavailableChunks().isEmpty());
        assertEquals(1L, service.statusSnapshot().metrics().stoppedLeaves());
    }

    @Test
    void validatesEndpointsAndPrunesOnlyExpiredPeersAcrossMultipleTorrents() {
        assertThrows(IllegalArgumentException.class, () -> TrackerService.validateEndpoint("", "127.0.0.1", 6881));
        assertThrows(IllegalArgumentException.class, () -> TrackerService.validateEndpoint("bad id", "127.0.0.1", 6881));
        assertThrows(IllegalArgumentException.class, () -> TrackerService.validateEndpoint("peer-1", "bad host!", 6881));
        assertThrows(IllegalArgumentException.class, () -> TrackerService.validateEndpoint("peer-1", "127.0.0.1", 0));
        assertDoesNotThrow(() -> TrackerService.validateEndpoint("peer_ipv6-1", "::1", 6881));

        var clock = new SteppedClock();
        var service = new TrackerService(clock, 20L);
        var metaA = metadata3Chunks("alpha.bin");
        var metaB = metadata3Chunks("beta.bin");

        service.register(metaA, "peer-a", "alice", "127.0.0.1", 6881);
        service.register(metaB, "peer-b", "bob", "127.0.0.1", 6882);

        // Advance 12s and refresh only peer-b
        clock.advanceSeconds(12);
        service.heartbeat(new HeartbeatRequest("peer-b", "bob", "127.0.0.1", 6882, metaB.fileId(), Set.of(0, 1, 2), null));

        // Advance another 10s -> peer-a is 22s old (> 20s TTL), peer-b is 10s old (<= 20s TTL)
        clock.advanceSeconds(10);
        int pruned = service.pruneDeadPeers();
        assertEquals(1, pruned);
        assertTrue(service.swarm(metaA.fileId()).isEmpty());
        assertEquals(1, service.swarm(metaB.fileId()).size());
        assertEquals(List.of(0, 1, 2), service.availability(metaA.fileId()).unavailableChunks());

        assertThrows(AppException.class, () -> service.get(null));
    }
}
