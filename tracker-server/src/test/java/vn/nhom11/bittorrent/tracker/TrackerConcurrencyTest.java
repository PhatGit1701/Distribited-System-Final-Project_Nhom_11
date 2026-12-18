package vn.nhom11.bittorrent.tracker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.shared.exception.AppException;
import vn.nhom11.bittorrent.shared.exception.ErrorCode;
import vn.nhom11.bittorrent.tracker.service.TrackerService;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class TrackerConcurrencyTest {

    static final class AtomicClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-01T00:00:00Z");

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static TorrentMetadata metadata(String name, int chunks, byte seed) {
        int chunkSize = 4;
        long fileSize = (long) chunks * chunkSize;
        List<String> hashes = new ArrayList<>(chunks);
        for (int i = 0; i < chunks; i++) {
            hashes.add(Hashing.sha256(new byte[]{seed, (byte) i, 1, 2}));
        }
        return new TorrentMetadata(Hashing.fileId(name, fileSize, chunkSize), name, fileSize,
                chunkSize, chunks, hashes, "http://localhost:8080");
    }

    @Test
    void handles32ConcurrentClientsRegisteringHeartbeatingQueryingAndPruningSafely() throws Exception {
        AtomicClock clock = new AtomicClock();
        TrackerService tracker = new TrackerService(clock, 20);
        int fileCount = 4;
        int chunksPerFile = 8;
        List<TorrentMetadata> files = new ArrayList<>();
        for (int f = 0; f < fileCount; f++) {
            TorrentMetadata m = metadata("stress-" + f + ".bin", chunksPerFile, (byte) f);
            tracker.register(m, "seeder-" + f, "seeder-" + f, "127.0.0.1", 6800 + f);
            files.add(m);
        }

        int workers = 32;
        int rounds = 40;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger totalOps = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        long t0 = System.nanoTime();
        try {
            for (int w = 0; w < workers; w++) {
                final int workerId = w;
                futures.add(pool.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    String peerId = "peer-" + workerId;
                    TorrentMetadata file = files.get(workerId % fileCount);
                    Set<Integer> owned = new HashSet<>();
                    for (int r = 0; r < rounds; r++) {
                        owned.add(r % chunksPerFile);
                        String event = owned.size() == chunksPerFile ? "completed" : null;
                        tracker.heartbeat(new HeartbeatRequest(peerId, peerId, "10.0.0." + (workerId + 1),
                                7000 + workerId, file.fileId(), owned, event));
                        totalOps.incrementAndGet();

                        List<PeerNodeInfo> swarm = tracker.swarm(file.fileId());
                        assertFalse(swarm.isEmpty());
                        totalOps.incrementAndGet();

                        SwarmAvailability avail = tracker.availability(file.fileId());
                        assertEquals(chunksPerFile, avail.availability().size());
                        for (int count : avail.availability()) {
                            assertTrue(count >= 1, "Initial seeder must keep every chunk available");
                        }
                        totalOps.incrementAndGet();

                        if (r % 8 == 0) {
                            tracker.pruneDeadPeers();
                            tracker.statusSnapshot();
                            totalOps.addAndGet(2);
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        double elapsedSec = Math.max(0.001, (System.nanoTime() - t0) / 1_000_000_000.0);
        System.out.printf(Locale.ROOT,
                "[TrackerConcurrencyTest] 32 threads completed %d ops in %.3fs (%.0f ops/sec)%n",
                totalOps.get(), elapsedSec, totalOps.get() / elapsedSec);

        // Every file must have 1 initial seeder + 8 worker peers = 9 active peers, all with 100% chunks
        for (TorrentMetadata file : files) {
            List<PeerNodeInfo> swarm = tracker.swarm(file.fileId());
            assertEquals(1 + (workers / fileCount), swarm.size());
            SwarmAvailability avail = tracker.availability(file.fileId());
            assertTrue(avail.unavailableChunks().isEmpty());
            assertTrue(avail.availability().stream().allMatch(c -> c == 1 + (workers / fileCount)));
        }

        // Advance past TTL and verify every peer is cleanly pruned
        clock.advanceSeconds(25);
        int pruned = tracker.pruneDeadPeers();
        assertEquals(fileCount * (1 + (workers / fileCount)), pruned);
        for (TorrentMetadata file : files) {
            assertTrue(tracker.swarm(file.fileId()).isEmpty());
        }
        assertEquals(pruned, tracker.statusSnapshot().metrics().prunedDeadPeers());
    }

    @Test
    void concurrentConflictingRegistrationsAllowExactlyOneWinner() throws Exception {
        AtomicClock clock = new AtomicClock();
        TrackerService tracker = new TrackerService(clock, 20);
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                TorrentMetadata meta = metadata("race-conflict.bin", 2, (byte) (idx + 1));
                futures.add(pool.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    try {
                        tracker.register(meta, "racer-" + idx, "racer-" + idx, "127.0.0.1", 7100 + idx);
                        succeeded.incrementAndGet();
                    } catch (AppException e) {
                        assertEquals(ErrorCode.CONFLICT, e.getErrorCode());
                        conflicts.incrementAndGet();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, succeeded.get());
        assertEquals(threads - 1, conflicts.get());
        assertEquals(threads - 1, tracker.statusSnapshot().metrics().conflicts());
    }

    @Test
    void pruneNeverEvictsPeerRevivedByFreshHeartbeat() {
        AtomicClock clock = new AtomicClock();
        TrackerService tracker = new TrackerService(clock, 20);
        TorrentMetadata meta = metadata("revive.bin", 2, (byte) 7);
        tracker.register(meta, "dead-peer", "dead", "127.0.0.1", 6881);
        tracker.heartbeat(new HeartbeatRequest("revived-peer", "alive", "127.0.0.1", 6882, meta.fileId(), Set.of(0)));

        // Advance past TTL, then revive one peer right before pruning
        clock.advanceSeconds(21);
        tracker.heartbeat(new HeartbeatRequest("revived-peer", "alive", "127.0.0.1", 6882, meta.fileId(), Set.of(0, 1), "completed"));

        int pruned = tracker.pruneDeadPeers();
        assertEquals(1, pruned);
        List<PeerNodeInfo> active = tracker.swarm(meta.fileId());
        assertEquals(1, active.size());
        assertEquals("revived-peer", active.getFirst().peerId());
        assertEquals(Set.of(0, 1), active.getFirst().availableChunks());
    }
}
