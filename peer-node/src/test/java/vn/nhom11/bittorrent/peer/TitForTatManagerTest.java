package vn.nhom11.bittorrent.peer;

import org.junit.jupiter.api.Test;
import vn.nhom11.bittorrent.peer.service.TitForTatManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TitForTatManagerTest {
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-10T10:00:00Z");
        void advanceSeconds(long seconds) { now = now.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void unchokesTopFourContributorsExpiresTenSecondWindowAndRotatesOptimisticEveryThirtySeconds() {
        var clock = new MutableClock();
        var policy = new TitForTatManager(clock, new Random(7));

        // 6 peers with distinct upload contributions in the trailing 10-second window
        policy.recordContribution("peer-1", 500_000);
        policy.recordContribution("peer-2", 400_000);
        policy.recordContribution("peer-3", 300_000);
        policy.recordContribution("peer-4", 200_000);
        policy.recordContribution("peer-5", 50_000);
        policy.registerPeer("peer-6"); // Brand-new newcomer with 0 bytes

        policy.recalculate();

        // Top-4 contributors must be unchoked
        assertEquals(Set.of("peer-1", "peer-2", "peer-3", "peer-4"), policy.unchokedPeers());
        for (String top : policy.unchokedPeers()) {
            assertTrue(policy.mayUpload(top, false));
        }

        // Exactly 1 optimistic peer chosen from the remaining candidates {peer-5, peer-6}
        String firstOptimistic = policy.optimisticPeer();
        assertNotNull(firstOptimistic);
        assertTrue(Set.of("peer-5", "peer-6").contains(firstOptimistic));
        String chokedPeer = firstOptimistic.equals("peer-5") ? "peer-6" : "peer-5";
        assertTrue(policy.mayUpload(firstOptimistic, false));
        assertFalse(policy.mayUpload(chokedPeer, false), "6th peer outside Top-4 and not optimistic must be choked");
        assertTrue(policy.mayUpload(chokedPeer, true), "Complete seeder uploads fairly to all peers");

        // Before 30s (e.g. at +10s), optimistic unchoke must NOT rotate if still outside Top-4
        clock.advanceSeconds(10);
        // Refresh top-4 so they remain in top-4 while their T=0 samples expire at cutoff = now - 10s
        policy.recordContribution("peer-1", 100_000);
        policy.recordContribution("peer-2", 90_000);
        policy.recordContribution("peer-3", 80_000);
        policy.recordContribution("peer-4", 70_000);
        assertEquals(0L, policy.contribution("peer-5"), "Samples older than 10 seconds must expire from sliding window");
        policy.recalculate();
        assertEquals(firstOptimistic, policy.optimisticPeer(), "Optimistic peer stays stable before 30s rotation");

        // At +30s total, optimistic unchoke MUST rotate to the other candidate
        clock.advanceSeconds(20);
        policy.recordContribution("peer-1", 100_000);
        policy.recordContribution("peer-2", 90_000);
        policy.recordContribution("peer-3", 80_000);
        policy.recordContribution("peer-4", 70_000);
        policy.recalculate();
        assertEquals(chokedPeer, policy.optimisticPeer(), "Optimistic slot must rotate to newcomer after 30s");
    }

    @Test
    void deduplicatesLocalAndReportedContributionsAndTracksUploadedBytes() {
        var clock = new MutableClock();
        var policy = new TitForTatManager(clock, new Random(1));

        policy.recordContribution("peer-a", 1024);
        // Peer reports 800 cumulative bytes (already covered by locally verified 1024 bytes) -> no double credit
        policy.recordReportedContribution("peer-a", 800);
        assertEquals(1024, policy.contribution("peer-a"));

        // Peer reports 1500 cumulative bytes -> only the delta (476 bytes) is newly credited
        policy.recordReportedContribution("peer-a", 1500);
        assertEquals(1500, policy.contribution("peer-a"));

        assertThrows(IllegalArgumentException.class, () -> policy.recordContribution("peer-a", -1));
        assertThrows(IllegalArgumentException.class, () -> policy.recordReportedContribution("peer-a", -1));

        assertEquals(0L, policy.uploadedTo("peer-a"));
        policy.recordUpload("peer-a", 262_144L);
        policy.recordUpload("peer-a", 131_072L);
        assertEquals(393_216L, policy.uploadedTo("peer-a"));
    }
}
