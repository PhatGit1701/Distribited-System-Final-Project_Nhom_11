package vn.nhom11.bittorrent.tracker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import com.fasterxml.jackson.databind.ObjectMapper;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.tracker.service.TrackerService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.task.scheduling.enabled=false")
@AutoConfigureMockMvc
class TrackerIntegrationTest {
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-23T00:00:00Z");

        synchronized void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return now;
        }
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;
    @Autowired
    TrackerService tracker;
    @Autowired
    MutableClock clock;

    private TorrentMetadata sampleMetadata(String name) {
        String h0 = Hashing.sha256(new byte[] { 1, 2, 3 });
        String h1 = Hashing.sha256(new byte[] { 4, 5 });
        return new TorrentMetadata(Hashing.fileId(name, 5, 3), name, 5, 3, 2, List.of(h0, h1), "http://localhost:8080");
    }

    @Test
    void registersTorrentTracksSwarmAndPrunesDeadPeersViaSoftStateHeartbeats() throws Exception {
        TorrentMetadata meta = sampleMetadata("video.bin");

        mvc.perform(post("/api/tracker/torrents")
                .param("peerId", "seeder-1")
                .param("username", "alice")
                .param("ipAddress", "127.0.0.1")
                .param("tcpPort", "6881")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(meta)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.fileId").value(meta.fileId()));

        mvc.perform(get("/api/tracker/torrents/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fileName").value("video.bin"));

        HeartbeatRequest leecherHb = new HeartbeatRequest("leecher-2", "bob", "127.0.0.1", 6882, meta.fileId(),
                Set.of(0));
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(leecherHb)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peerId").value("leecher-2"));

        mvc.perform(get("/api/tracker/swarm/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        mvc.perform(get("/api/tracker/availability/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availability[0]").value(2))
                .andExpect(jsonPath("$.availability[1]").value(1));

        // Advance 15s and refresh only seeder-1; after another 10s, leecher-2 expires (TTL=20s)
        clock.advanceSeconds(15);
        tracker.heartbeat(new HeartbeatRequest("seeder-1", "alice", "127.0.0.1", 6881, meta.fileId(), Set.of(0, 1)));
        clock.advanceSeconds(10);

        int pruned = tracker.pruneDeadPeers();
        assertTrue(pruned >= 1);

        List<PeerNodeInfo> remaining = tracker.swarm(meta.fileId());
        assertEquals(1, remaining.size());
        assertEquals("seeder-1", remaining.getFirst().peerId());
    }

    @Test
    void filtersExpiredPeersAtReadTimeBeforePruneRuns() throws Exception {
        TorrentMetadata meta = sampleMetadata("read-time-expiry.bin");
        tracker.register(meta, "rt-seeder", "alice", "127.0.0.1", 6901);
        tracker.heartbeat(new HeartbeatRequest("rt-leecher", "bob", "127.0.0.1", 6902, meta.fileId(), Set.of(0)));

        // Advance 25s (> 20s TTL) WITHOUT calling pruneDeadPeers()
        clock.advanceSeconds(25);

        mvc.perform(get("/api/tracker/swarm/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mvc.perform(get("/api/tracker/availability/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availability[0]").value(0))
                .andExpect(jsonPath("$.availability[1]").value(0))
                .andExpect(jsonPath("$.unavailableChunks", contains(0, 1)));
    }

    @Test
    void gracefulStopRemovesPeerImmediatelyWhileKeepingDirectoryEntry() throws Exception {
        TorrentMetadata meta = sampleMetadata("graceful-stop.bin");
        tracker.register(meta, "stop-peer", "alice", "127.0.0.1", 6911);

        HeartbeatRequest stop = new HeartbeatRequest("stop-peer", "alice", "127.0.0.1", 6911,
                meta.fileId(), Set.of(), "stopped");
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(stop)))
                .andExpect(status().isOk());

        // Immediately removed from swarm and availability drops to 0
        mvc.perform(get("/api/tracker/swarm/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/tracker/availability/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unavailableChunks", contains(0, 1)));

        // Metadata still exists in Directory
        mvc.perform(get("/api/tracker/torrents/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fileName").value("graceful-stop.bin"));
    }

    @Test
    void reregistrationIsIdempotentAndReplacesEndpointWithoutDuplicates() throws Exception {
        TorrentMetadata meta = sampleMetadata("rejoin.bin");
        tracker.register(meta, "rejoin-peer", "alice", "127.0.0.1", 6921);

        // Same peer restarts on a new port and re-registers identical metadata
        mvc.perform(post("/api/tracker/torrents")
                .param("peerId", "rejoin-peer")
                .param("username", "alice")
                .param("ipAddress", "192.168.1.50")
                .param("tcpPort", "7921")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(meta)))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/tracker/swarm/" + meta.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].ipAddress").value("192.168.1.50"))
                .andExpect(jsonPath("$[0].tcpPort").value(7921));
    }

    @Test
    void rejectsConflictingMetadataWith409AndPreservesOriginal() throws Exception {
        TorrentMetadata original = sampleMetadata("conflict.bin");
        tracker.register(original, "orig-peer", "alice", "127.0.0.1", 6931);

        String altHash0 = Hashing.sha256(new byte[] { 9, 9, 9 });
        String altHash1 = Hashing.sha256(new byte[] { 8, 8 });
        TorrentMetadata conflicting = new TorrentMetadata(
                original.fileId(), original.fileName(), original.fileSize(), original.chunkSize(),
                original.totalChunks(), List.of(altHash0, altHash1), original.trackerUrl());

        mvc.perform(post("/api/tracker/torrents")
                .param("peerId", "other-peer")
                .param("ipAddress", "127.0.0.1")
                .param("tcpPort", "6932")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(conflicting)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertEquals(original, tracker.get(original.fileId()));
    }

    @Test
    void rejectsInvalidRequestsAndUnknownTorrentsWithStructuredErrors() throws Exception {
        TorrentMetadata meta = sampleMetadata("validation.bin");
        tracker.register(meta, "val-seeder", "alice", "127.0.0.1", 6941);

        // Out-of-bounds chunk index -> 400
        HeartbeatRequest badChunk = new HeartbeatRequest("p1", "bob", "127.0.0.1", 6942, meta.fileId(), Set.of(99));
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(badChunk)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // "completed" event with missing chunks -> 400
        HeartbeatRequest fakeComplete = new HeartbeatRequest("p1", "bob", "127.0.0.1", 6942, meta.fileId(), Set.of(0), "completed");
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(fakeComplete)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Invalid lifecycle event -> 400
        HeartbeatRequest badEvent = new HeartbeatRequest("p1", "bob", "127.0.0.1", 6942, meta.fileId(), Set.of(0), "exploded");
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(badEvent)))
                .andExpect(status().isBadRequest());

        // Invalid TCP port -> 400
        HeartbeatRequest badPort = new HeartbeatRequest("p1", "bob", "127.0.0.1", 70000, meta.fileId(), Set.of(0));
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(badPort)))
                .andExpect(status().isBadRequest());

        // Malformed JSON -> 400 MALFORMED_JSON
        mvc.perform(post("/api/tracker/heartbeat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_JSON"));

        // Unknown fileId -> 404 TORRENT_NOT_FOUND
        String missingId = Hashing.sha256("does-not-exist");
        mvc.perform(get("/api/tracker/torrents/" + missingId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TORRENT_NOT_FOUND"));
        mvc.perform(get("/api/tracker/swarm/" + missingId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TORRENT_NOT_FOUND"));
        mvc.perform(get("/api/tracker/availability/" + missingId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TORRENT_NOT_FOUND"));
    }

    @Test
    void supportsEmptyZeroByteTorrentEndToEnd() throws Exception {
        TorrentMetadata empty = new TorrentMetadata(
                Hashing.fileId("empty.txt", 0, TorrentMetadata.DEFAULT_CHUNK_SIZE),
                "empty.txt", 0, TorrentMetadata.DEFAULT_CHUNK_SIZE, 0, List.of(), "http://localhost:8080");

        mvc.perform(post("/api/tracker/torrents")
                .param("peerId", "empty-seeder")
                .param("ipAddress", "127.0.0.1")
                .param("tcpPort", "6951")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(empty)))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/tracker/availability/" + empty.fileId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availability.length()").value(0))
                .andExpect(jsonPath("$.unavailableChunks.length()").value(0));
    }

    @Test
    void exposesStatusSnapshotTorrentDownloadAndWebConsole(@TempDir Path temp) throws Exception {
        TorrentMetadata meta = sampleMetadata("console-demo.bin");
        tracker.register(meta, "obs-seeder", "alice", "127.0.0.1", 6961);
        clock.advanceSeconds(7);

        // /api/tracker/status reports TTL countdown, metrics, and control-plane events
        mvc.perform(get("/api/tracker/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peerTtlSeconds").value(20))
                .andExpect(jsonPath("$.metrics.totalTorrents", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.metrics.registrations", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.torrents[?(@.metadata.fileId == '" + meta.fileId() + "')].peers[0].remainingTtlSeconds", contains(13)))
                .andExpect(jsonPath("$.recentEvents[?(@.type == 'REGISTER' && @.fileId == '" + meta.fileId() + "')]", hasSize(greaterThanOrEqualTo(1))));

        // /api/tracker/torrents/{fileId}/download returns valid round-trippable .torrent.json
        byte[] downloaded = mvc.perform(get("/api/tracker/torrents/" + meta.fileId() + "/download"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", containsString("console-demo.bin.torrent.json")))
                .andReturn().getResponse().getContentAsByteArray();
        Path saved = temp.resolve("downloaded.torrent.json");
        Files.write(saved, downloaded);
        assertEquals(meta, TorrentGenerator.read(saved));

        // Root URL serves the standalone Tracker Control-Plane Console HTML
        mvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("Central Tracker")));
    }
}
