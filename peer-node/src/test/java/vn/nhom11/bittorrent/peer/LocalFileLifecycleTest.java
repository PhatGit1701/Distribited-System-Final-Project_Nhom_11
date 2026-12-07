package vn.nhom11.bittorrent.peer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import vn.nhom11.bittorrent.peer.client.HttpTrackerClient;
import vn.nhom11.bittorrent.peer.config.PeerProperties;
import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import vn.nhom11.bittorrent.peer.model.DownloadSettings;
import vn.nhom11.bittorrent.peer.model.PeerIdentity;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.peer.service.NodeDashboardService;
import vn.nhom11.bittorrent.peer.service.NodeService;
import vn.nhom11.bittorrent.peer.service.ParallelDownloadManager;
import vn.nhom11.bittorrent.peer.service.PeerRuntime;
import vn.nhom11.bittorrent.peer.service.TitForTatManager;
import vn.nhom11.bittorrent.shared.HeartbeatRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class LocalFileLifecycleTest {
    @TempDir Path temp;

    @Test
    void stopSeedingKeepsFileOnDiskWhileDeleteLocalRemovesOnlySelectedFile() throws Exception {
        Path sourceA = temp.resolve("lectureA.txt");
        Path sourceB = temp.resolve("slidesB.txt");
        Files.writeString(sourceA, "Distributed Systems Track A - File A", StandardCharsets.UTF_8);
        Files.writeString(sourceB, "Distributed Systems Track A - File B", StandardCharsets.UTF_8);

        var tracker = mock(HttpTrackerClient.class);
        var hub = new NodeEventHub(new DefaultListableBeanFactory().getBeanProvider(SimpMessagingTemplate.class));
        var policy = new TitForTatManager(Clock.systemUTC(), new Random(1));
        var identity = new PeerIdentity("peer-1", "peer-1", "127.0.0.1", 6881);
        var properties = new PeerProperties(
                "peer-1", "peer-1", "", "", "http://localhost:8080", "127.0.0.1",
                new PeerProperties.Tcp(6881), temp.resolve("storage"), "", "", false, 120);

        try (var store = new ChunkStore(properties.storage().resolve("peer-1"));
             var downloader = new ParallelDownloadManager(identity, store, tracker, policy, DownloadSettings.defaults(), e -> {});
             var dashboard = new NodeDashboardService(
                     new PeerRuntime(properties, identity, store, policy, tracker, downloader, hub),
                     tracker, downloader, store, hub)) {

            var runtime = new PeerRuntime(properties, identity, store, policy, tracker, downloader, hub);
            var service = new NodeService(runtime, properties, tracker, store, hub, dashboard, policy);

            var metaA = runtime.publish(sourceA);
            var metaB = runtime.publish(sourceB);

            assertTrue(store.get(metaA.fileId()).shareable());
            assertTrue(store.get(metaB.fileId()).shareable());

            // Level 1: Stop seeding File A -> leaves swarm ("stopped" heartbeat), stops serving chunks, keeps local file
            var stoppedView = service.stopSeeding(metaA.fileId());
            assertEquals("STOPPED", stoppedView.status());
            assertFalse(store.get(metaA.fileId()).shareable(), "Stopped file must not serve chunks");
            assertTrue(store.get(metaA.fileId()).complete(), "Local file content must remain intact on disk");
            assertNotNull(service.file(metaA.fileId()), "User can still export/save File A locally");
            assertTrue(store.get(metaB.fileId()).shareable(), "File B must remain untouched and seeding");
            verify(tracker, atLeastOnce()).heartbeat(argThat((HeartbeatRequest r) ->
                    metaA.fileId().equals(r.fileId()) && "stopped".equals(r.event())));

            // Resume seeding File A -> re-announces without re-downloading
            var resumedView = service.resumeSeeding(metaA.fileId());
            assertEquals("SEEDING", resumedView.status());
            assertTrue(store.get(metaA.fileId()).shareable());

            // Level 3: Delete local data of ONLY File A (even if backup/extra files exist in directory)
            Path folderA = store.get(metaA.fileId()).path().getParent();
            Path folderB = store.get(metaB.fileId()).path().getParent();
            Files.write(folderA.resolve("bitfield.before-recovery.bak"), new byte[]{1, 2, 3});
            service.deleteLocalFile(metaA.fileId());

            assertNull(store.get(metaA.fileId()), "File A must be evicted from ChunkStore");
            assertFalse(Files.exists(folderA), "File A directory must be deleted from disk even with .bak files");
            assertNull(hub.view(metaA.fileId()), "File A local transfer state must be cleared");

            assertNotNull(store.get(metaB.fileId()), "File B must still exist in ChunkStore");
            assertTrue(Files.exists(folderB.resolve("content.bin")), "File B content on disk must remain intact");
            assertEquals("SEEDING", hub.view(metaB.fileId()).status());

            // Downloading when 0 online remote peers hold chunks (availability = 0) must fail immediately without stalling
            when(tracker.metadata(metaA.fileId())).thenReturn(metaA);
            when(tracker.swarm(metaA.fileId())).thenReturn(java.util.List.of());
            var zeroAvailError = assertThrows(vn.nhom11.bittorrent.shared.exception.AppException.class,
                    () -> service.download(metaA.fileId()));
            assertEquals(vn.nhom11.bittorrent.shared.exception.ErrorCode.CONFLICT, zeroAvailError.getErrorCode());
            assertFalse(dashboard.active(), "Zero-availability download must not start a stuck background job");

            // Re-downloading File B when THIS peer is the ONLY seeder must also fail before evicting local copy
            when(tracker.metadata(metaB.fileId())).thenReturn(metaB);
            when(tracker.swarm(metaB.fileId())).thenReturn(java.util.List.of(
                    new vn.nhom11.bittorrent.shared.PeerNodeInfo("peer-1", "peer-1", "127.0.0.1", 6881,
                            java.util.Set.of(0), java.time.Instant.now())));
            assertThrows(vn.nhom11.bittorrent.shared.exception.AppException.class,
                    () -> service.download(metaB.fileId()));
            assertNotNull(store.get(metaB.fileId()), "Must not delete own complete copy when no other peer has the file");
            assertTrue(store.get(metaB.fileId()).complete());
        }
    }
}
