package vn.nhom11.bittorrent.tracker;

import org.junit.jupiter.api.Test;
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

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class TrackerIntegrationTest {
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-23T00:00:00Z");

        void advanceSeconds(long seconds) {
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
        public Instant instant() {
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

        // Advance 15s and refresh only seeder-1; after another 10s, leecher-2 expires
        // (TTL=20s)
        clock.advanceSeconds(15);
        tracker.heartbeat(new HeartbeatRequest("seeder-1", "alice", "127.0.0.1", 6881, meta.fileId(), Set.of(0, 1)));
        clock.advanceSeconds(10);

        int pruned = tracker.pruneDeadPeers();
        assertTrue(pruned >= 1);

        List<PeerNodeInfo> remaining = tracker.swarm(meta.fileId());
        assertEquals(1, remaining.size());
        assertEquals("seeder-1", remaining.getFirst().peerId());
    }
}
