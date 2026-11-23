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
        for (var file : store.all()) {
            events.seeded(file, identity);
            try {
                tracker.register(file.metadata(), identity);
                downloader.advertise(file);
            } catch (IOException ignored) {}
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

    public PeerIdentity identity() { return identity; }
    public boolean authenticated() { return true; }

    @Scheduled(fixedDelay = 5000)
    public void heartbeat() {
        if (store.all().isEmpty()) {
            try { tracker.list(); } catch (IOException ignored) {}
        }
        for (var file : store.all()) downloader.advertise(file);
        events.log("HEARTBEAT", tracker.health().healthy() ? "Tracker connected" : "Tracker heartbeat unavailable");
    }

    @Scheduled(fixedRate = 10000)
    public void updateChoking() {
        policy.recalculate();
        events.log("POLICY", "Unchoked=" + policy.unchokedPeers() + ", optimistic=" + policy.optimisticPeer());
    }
}
