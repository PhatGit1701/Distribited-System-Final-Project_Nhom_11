package vn.nhom11.bittorrent.tracker.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import vn.nhom11.bittorrent.shared.PeerNodeInfo;
import vn.nhom11.bittorrent.shared.TorrentMetadata;
import vn.nhom11.bittorrent.tracker.dto.TrackerEvent;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lock-free control-plane metrics and bounded event log for the Central Tracker.
 * Records significant lifecycle transitions (REGISTER, PEER_JOIN, CHUNK_UPDATE,
 * COMPLETED, PEER_STOPPED, PEER_PRUNED, CONFLICT) without spamming on steady keep-alives.
 */
@Component
public class TrackerObservability {
    private static final Logger log = LoggerFactory.getLogger(TrackerObservability.class);
    private static final int MAX_EVENTS = 200;

    private final Clock clock;
    private final Instant startedAt;
    private final LongAdder registrations = new LongAdder();
    private final LongAdder heartbeats = new LongAdder();
    private final LongAdder swarmQueries = new LongAdder();
    private final LongAdder availabilityQueries = new LongAdder();
    private final LongAdder stoppedLeaves = new LongAdder();
    private final LongAdder prunedDeadPeers = new LongAdder();
    private final LongAdder conflicts = new LongAdder();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicInteger eventCount = new AtomicInteger();
    private final ConcurrentLinkedDeque<TrackerEvent> events = new ConcurrentLinkedDeque<>();

    public TrackerObservability(Clock clock) {
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    public Instant startedAt() {
        return startedAt;
    }

    public void recordRegistration(TorrentMetadata metadata, String peerId, String displayName,
                                   String ipAddress, int tcpPort, boolean isNewTorrent) {
        registrations.increment();
        String verb = isNewTorrent ? "Registered torrent" : "Re-registered torrent";
        String msg = verb + " \"" + metadata.fileName() + "\" (" + metadata.fileSize() + " B, "
                + metadata.totalChunks() + " chunks) by " + displayName + " (" + ipAddress + ":" + tcpPort + ")";
        emit("REGISTER", metadata.fileId(), peerId, msg);
        log.info("[TRACKER] REGISTER fileId={} name=\"{}\" chunks={} peer={} endpoint={}:{}",
                shortId(metadata.fileId()), metadata.fileName(), metadata.totalChunks(), peerId, ipAddress, tcpPort);
    }

    public void recordConflict(String fileId, String peerId, String reason) {
        conflicts.increment();
        emit("CONFLICT", fileId, peerId, reason);
        log.warn("[TRACKER] CONFLICT fileId={} peer={} reason={}", shortId(fileId), peerId, reason);
    }

    public void incrementHeartbeats() {
        heartbeats.increment();
    }

    public void incrementSwarmQueries() {
        swarmQueries.increment();
    }

    public void incrementAvailabilityQueries() {
        availabilityQueries.increment();
    }

    public void recordPeerJoin(TorrentMetadata metadata, PeerNodeInfo peer) {
        int have = peer.availableChunks().size();
        int total = metadata.totalChunks();
        String role = have >= total ? "SEEDER" : "LEECHER";
        String msg = peer.username() + " (" + peer.ipAddress() + ":" + peer.tcpPort() + ") joined \""
                + metadata.fileName() + "\" as " + role + " (" + have + "/" + total + " chunks)";
        emit("PEER_JOIN", metadata.fileId(), peer.peerId(), msg);
        log.info("[TRACKER] PEER_JOIN fileId={} peer={} role={} chunks={}/{} endpoint={}:{}",
                shortId(metadata.fileId()), peer.peerId(), role, have, total, peer.ipAddress(), peer.tcpPort());
    }

    public void recordChunkUpdate(TorrentMetadata metadata, PeerNodeInfo previous, PeerNodeInfo current) {
        int prevChunks = previous.availableChunks().size();
        int currChunks = current.availableChunks().size();
        boolean endpointChanged = !previous.ipAddress().equals(current.ipAddress())
                || previous.tcpPort() != current.tcpPort();
        StringBuilder msg = new StringBuilder();
        msg.append(current.username()).append(" updated \"").append(metadata.fileName()).append("\": ")
                .append(prevChunks).append(" -> ").append(currChunks).append("/")
                .append(metadata.totalChunks()).append(" chunks");
        if (endpointChanged) {
            msg.append(" (endpoint ").append(current.ipAddress()).append(":").append(current.tcpPort()).append(")");
        }
        emit("CHUNK_UPDATE", metadata.fileId(), current.peerId(), msg.toString());
        log.info("[TRACKER] CHUNK_UPDATE fileId={} peer={} chunks={}->{}/{}",
                shortId(metadata.fileId()), current.peerId(), prevChunks, currChunks, metadata.totalChunks());
    }

    public void recordCompleted(TorrentMetadata metadata, PeerNodeInfo peer) {
        String msg = peer.username() + " completed \"" + metadata.fileName() + "\" ("
                + metadata.totalChunks() + "/" + metadata.totalChunks() + " chunks) -> now SEEDER";
        emit("COMPLETED", metadata.fileId(), peer.peerId(), msg);
        log.info("[TRACKER] COMPLETED fileId={} peer={} chunks={}/{}",
                shortId(metadata.fileId()), peer.peerId(), metadata.totalChunks(), metadata.totalChunks());
    }

    public void recordStopped(TorrentMetadata metadata, String peerId, String displayName) {
        stoppedLeaves.increment();
        String msg = displayName + " gracefully left swarm for \"" + metadata.fileName() + "\" (event=stopped)";
        emit("PEER_STOPPED", metadata.fileId(), peerId, msg);
        log.info("[TRACKER] PEER_STOPPED fileId={} peer={} name=\"{}\"",
                shortId(metadata.fileId()), peerId, metadata.fileName());
    }

    public void recordPruned(TorrentMetadata metadata, String fileId, PeerNodeInfo peer, Duration age, Duration ttl) {
        prunedDeadPeers.increment();
        String fileLabel = metadata != null ? "\"" + metadata.fileName() + "\"" : shortId(fileId);
        double ageSec = Math.max(0L, age.toMillis()) / 1000.0;
        String msg = "Pruned dead peer " + peer.username() + " (" + peer.ipAddress() + ":" + peer.tcpPort()
                + ") from " + fileLabel + " — silent for " + String.format(java.util.Locale.ROOT, "%.1fs", ageSec)
                + " (> TTL " + ttl.toSeconds() + "s)";
        emit("PEER_PRUNED", fileId, peer.peerId(), msg);
        log.warn("[TRACKER] PEER_PRUNED fileId={} peer={} endpoint={}:{} silent={}s ttl={}s",
                shortId(fileId), peer.peerId(), peer.ipAddress(), peer.tcpPort(),
                String.format(java.util.Locale.ROOT, "%.1f", ageSec), ttl.toSeconds());
    }

    public long registrations() { return registrations.sum(); }
    public long heartbeats() { return heartbeats.sum(); }
    public long swarmQueries() { return swarmQueries.sum(); }
    public long availabilityQueries() { return availabilityQueries.sum(); }
    public long stoppedLeaves() { return stoppedLeaves.sum(); }
    public long prunedDeadPeers() { return prunedDeadPeers.sum(); }
    public long conflicts() { return conflicts.sum(); }

    public List<TrackerEvent> recentEvents() {
        return List.copyOf(events);
    }

    private void emit(String type, String fileId, String peerId, String message) {
        TrackerEvent event = new TrackerEvent(sequence.incrementAndGet(), clock.instant(), type, fileId, peerId, message);
        events.addLast(event);
        if (eventCount.incrementAndGet() > MAX_EVENTS) {
            while (eventCount.get() > MAX_EVENTS) {
                if (events.pollFirst() != null) {
                    eventCount.decrementAndGet();
                } else {
                    break;
                }
            }
        }
    }

    private static String shortId(String id) {
        if (id == null || id.length() <= 12) return String.valueOf(id);
        return id.substring(0, 8) + ".." + id.substring(id.length() - 4);
    }
}
