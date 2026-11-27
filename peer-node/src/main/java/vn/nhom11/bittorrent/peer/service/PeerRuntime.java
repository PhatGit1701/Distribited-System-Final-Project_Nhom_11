package vn.nhom11.bittorrent.peer.service;

import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import vn.nhom11.bittorrent.peer.config.PeerProperties;
import vn.nhom11.bittorrent.peer.client.HttpTrackerClient;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.peer.model.PeerIdentity;

import org.springframework.boot.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import vn.nhom11.bittorrent.shared.*;
import java.io.IOException;
import java.nio.file.Path;

@Component
public class PeerRuntime implements ApplicationRunner {
    private final PeerProperties properties;
    private volatile PeerIdentity identity;
    private final ChunkStore store;
    private final TitForTatManager policy;
    private final HttpTrackerClient tracker;
    private final ParallelDownloadManager downloader;
    private final NodeEventHub events;

    public PeerRuntime(PeerProperties properties, PeerIdentity identity, ChunkStore store,
                       TitForTatManager policy, HttpTrackerClient tracker, ParallelDownloadManager downloader, NodeEventHub events) {
        this.properties = properties;
        this.identity = identity;
        this.store = store;
        this.policy = policy;
        this.tracker = tracker;
        this.downloader = downloader;
        this.events = events;
    }

    @Override
    public void run(ApplicationArguments arguments) throws IOException {
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO,
                "Peer " + identity.peerId() + " (" + identity.username() + ") TCP " + identity.ipAddress() + ":" + identity.tcpPort());
        for (var file : store.allStored()) {
            if (file.shareable()) {
                events.seeded(file, identity);
                try {
                    tracker.register(file.metadata(), identity);
                    downloader.advertise(file);
                } catch (IOException ignored) {}
            } else if (file.complete()) {
                events.stoppedSeeding(file);
            }
        }
        if (!properties.seedFile().isBlank()) publish(Path.of(properties.seedFile()));
        if (!properties.downloadFileId().isBlank()) download(properties.downloadFileId());
    }

    public synchronized TorrentMetadata publish(Path source) throws IOException {
        var file = store.stageSeed(source, TorrentMetadata.DEFAULT_CHUNK_SIZE, properties.trackerUrl());
        try {
            tracker.register(file.metadata(), identity);
            file.announce();
        } catch (IOException | RuntimeException error) {
            try { store.discardUnpublished(file); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
        downloader.advertise(file);
        events.seeded(file, identity);
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO, "Published fileId=" + file.metadata().fileId());
        return file.metadata();
    }

    public Path download(String fileId) throws IOException {
        return download(fileId, () -> false);
    }

    public Path download(String fileId, java.util.function.BooleanSupplier cancellation) throws IOException {
        boolean startup = events.view(fileId) == null;
        if (startup) {
            events.begin(tracker.metadata(fileId));
            events.status(fileId, "DOWNLOADING", null);
        }
        Path result;
        try {
            result = downloader.download(fileId, cancellation);
        } catch (IOException error) {
            if (startup) events.status(fileId, cancellation.getAsBoolean() ? "CANCELLED" : "FAILED", error.getMessage());
            throw error;
        }
        if (startup) events.status(fileId, "COMPLETED", null);
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO, "Download completed: " + result);
        return result;
    }

    /** Level 1: Peer leaves the swarm for this single file and stops serving chunks, keeping local disk data. */
    public synchronized NodeEventHub.DownloadView stopSeeding(String fileId) throws IOException {
        var file = store.get(fileId);
        if (file == null) {
            throw new vn.nhom11.bittorrent.shared.exception.AppException(
                    vn.nhom11.bittorrent.shared.exception.ErrorCode.FILE_NOT_AVAILABLE, "File is not stored on this peer");
        }
        file.stopSharing();
        notifyStopped(fileId);
        return events.stoppedSeeding(file);
    }

    /** Re-joins the swarm for an already stored local file without re-downloading. */
    public synchronized NodeEventHub.DownloadView resumeSeeding(String fileId) throws IOException {
        var file = store.get(fileId);
        if (file == null || file.availableChunks().isEmpty()) {
            throw new vn.nhom11.bittorrent.shared.exception.AppException(
                    vn.nhom11.bittorrent.shared.exception.ErrorCode.FILE_NOT_AVAILABLE, "No verified chunks on disk to seed");
        }
        file.announce();
        downloader.advertise(file);
        if (file.complete()) {
            events.seeded(file, identity);
        } else {
            events.status(fileId, "SEEDING", null);
        }
        return events.view(fileId);
    }

    /** Level 3: Deletes local file content, bitfield, and metadata for ONLY the selected fileId on this peer's disk. */
    public synchronized void deleteLocalFile(String fileId) throws IOException {
        var file = store.get(fileId);
        var view = events.view(fileId);
        if (file == null && view == null) {
            throw new vn.nhom11.bittorrent.shared.exception.AppException(
                    vn.nhom11.bittorrent.shared.exception.ErrorCode.FILE_NOT_AVAILABLE, "No local data for this file on this peer");
        }
        String fileName = file != null ? file.metadata().fileName() : view.metadata().fileName();
        notifyStopped(fileId);
        store.evict(fileId);
        events.remove(fileId, fileName);
    }

    private void notifyStopped(String fileId) {
        try {
            tracker.heartbeat(new HeartbeatRequest(
                    identity.peerId(), identity.username(), identity.ipAddress(), identity.tcpPort(),
                    fileId, java.util.Set.of(), "stopped"));
        } catch (IOException | RuntimeException ignored) {
            // Best-effort: local state is already updated even if tracker is temporarily unreachable
        }
    }

    public PeerIdentity identity() { return identity; }
    public boolean authenticated() { return true; }

    @Scheduled(fixedDelay = 5000)
    public void heartbeat() {
        if (store.all().isEmpty()) {
            try { tracker.list(); } catch (IOException ignored) {}
        }
        for (var file : store.all()) downloader.advertise(file);
    }

    @Scheduled(fixedRate = 10000)
    public void updateChoking() {
        policy.recalculate();
    }
}
