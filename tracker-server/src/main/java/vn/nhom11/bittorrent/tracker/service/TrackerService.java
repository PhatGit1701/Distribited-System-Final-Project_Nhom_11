package vn.nhom11.bittorrent.tracker.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.shared.exception.*;
import vn.nhom11.bittorrent.tracker.dto.TrackerStatusSnapshot;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Student 1 — Central Tracker & Directory Server:
 * Stores .torrent metadata in a concurrent directory, tracks active peer nodes
 * holding specific file chunks, and prunes dead peers via periodic soft-state heartbeats.
 */
@Service
public class TrackerService {
    private final ConcurrentHashMap<String, TorrentMetadata> torrents = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, PeerNodeInfo>> swarms = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Duration peerTtl;
    private final long pruneIntervalMs;
    private final TrackerObservability observability;

    public TrackerService(Clock clock, long ttlSeconds) {
        this(clock, ttlSeconds, 5000L, new TrackerObservability(clock));
    }

    @Autowired
    public TrackerService(Clock clock,
                          @Value("${tracker.swarm.ttl-seconds:20}") long ttlSeconds,
                          @Value("${tracker.swarm.prune-ms:5000}") long pruneIntervalMs,
                          TrackerObservability observability) {
        this.clock = clock;
        this.peerTtl = Duration.ofSeconds(Math.max(1, ttlSeconds));
        this.pruneIntervalMs = Math.max(100L, pruneIntervalMs);
        this.observability = observability;
    }

    public static void validateEndpoint(String peerId, String address, int port) {
        if (peerId == null || !peerId.matches("[a-zA-Z0-9_-]{1,128}")
                || address == null || address.length() > 253
                || !address.matches("[a-zA-Z0-9:.%-]+")
                || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid peerId, ipAddress or tcpPort");
        }
    }

    public synchronized TorrentMetadata register(TorrentMetadata metadata, String peerId, String username,
                                                 String ipAddress, int tcpPort) {
        if (metadata == null) throw new IllegalArgumentException("Torrent metadata is required");
        validateEndpoint(peerId, ipAddress, tcpPort);
        TorrentMetadata existing = torrents.get(metadata.fileId());
        if (existing != null && !existing.equals(metadata)) {
            observability.recordConflict(metadata.fileId(), peerId,
                    "Conflicting metadata for \"" + metadata.fileName() + "\" (existing hashes differ)");
            throw new AppException(ErrorCode.CONFLICT, "Conflicting metadata for fileId " + metadata.fileId());
        }
        boolean isNewTorrent = (existing == null);
        torrents.put(metadata.fileId(), metadata);
        Set<Integer> allChunks = IntStream.range(0, metadata.totalChunks()).boxed().collect(Collectors.toSet());
        String displayName = (username == null || username.isBlank()) ? peerId : username;
        observability.recordRegistration(metadata, peerId, displayName, ipAddress, tcpPort, isNewTorrent);
        heartbeat(new HeartbeatRequest(peerId, displayName, ipAddress, tcpPort, metadata.fileId(), allChunks, "started"));
        return metadata;
    }

    public List<TorrentMetadata> list() {
        return torrents.values().stream()
                .sorted(Comparator.comparing(TorrentMetadata::fileName).thenComparing(TorrentMetadata::fileId))
                .toList();
    }

    public TorrentMetadata get(String fileId) {
        TorrentMetadata metadata = fileId == null ? null : torrents.get(fileId);
        if (metadata == null) throw new AppException(ErrorCode.TORRENT_NOT_FOUND, "Torrent not found");
        return metadata;
    }

    public PeerNodeInfo heartbeat(HeartbeatRequest r) {
        if (r == null) throw new IllegalArgumentException("Heartbeat request is required");
        validateEndpoint(r.peerId(), r.ipAddress(), r.tcpPort());
        if (r.fileId() == null || r.fileId().isBlank()) throw new IllegalArgumentException("fileId is required");
        TorrentMetadata metadata = get(r.fileId());
        int totalChunks = metadata.totalChunks();
        if (r.availableChunks() == null || r.availableChunks().stream().anyMatch(i -> i < 0 || i >= totalChunks)) {
            throw new IllegalArgumentException("Invalid availableChunks");
        }
        if (r.event() != null && !Set.of("started", "completed", "stopped").contains(r.event())) {
            throw new IllegalArgumentException("Invalid lifecycle event");
        }
        if ("completed".equals(r.event()) && r.availableChunks().size() != totalChunks) {
            throw new IllegalArgumentException("Completed event requires every chunk");
        }
        observability.incrementHeartbeats();
        String displayName = (r.username() == null || r.username().isBlank()) ? r.peerId() : r.username();
        Instant now = clock.instant();
        var swarm = swarms.computeIfAbsent(r.fileId(), k -> new ConcurrentHashMap<>());
        if ("stopped".equals(r.event())) {
            PeerNodeInfo removed = swarm.remove(r.peerId());
            if (removed != null) {
                observability.recordStopped(metadata, r.peerId(), displayName);
            }
            return removed != null ? removed : new PeerNodeInfo(r.peerId(), displayName, r.ipAddress(), r.tcpPort(), r.availableChunks(), now);
        }
        PeerNodeInfo info = new PeerNodeInfo(r.peerId(), displayName, r.ipAddress(), r.tcpPort(), r.availableChunks(), now);
        PeerNodeInfo previous = swarm.put(r.peerId(), info);
        if (previous == null || !isAlive(previous)) {
            observability.recordPeerJoin(metadata, info);
        } else if ("completed".equals(r.event()) && previous.availableChunks().size() < totalChunks) {
            observability.recordCompleted(metadata, info);
        } else if (previous.availableChunks().size() != info.availableChunks().size()
                || !previous.ipAddress().equals(info.ipAddress())
                || previous.tcpPort() != info.tcpPort()) {
            observability.recordChunkUpdate(metadata, previous, info);
        }
        return info;
    }

    public List<PeerNodeInfo> swarm(String fileId) {
        get(fileId);
        observability.incrementSwarmQueries();
        return activePeersInternal(fileId);
    }

    public SwarmAvailability availability(String fileId) {
        TorrentMetadata metadata = get(fileId);
        observability.incrementAvailabilityQueries();
        return computeAvailability(metadata, activePeersInternal(fileId));
    }

    public TrackerStatusSnapshot statusSnapshot() {
        Instant now = clock.instant();
        long uptimeSeconds = Math.max(0L, Duration.between(observability.startedAt(), now).toSeconds());
        List<TorrentMetadata> allTorrents = list();
        List<TrackerStatusSnapshot.TorrentSwarmSummary> summaries = new ArrayList<>(allTorrents.size());
        Set<String> uniquePeerIds = new HashSet<>();
        int totalActiveEntries = 0;

        for (TorrentMetadata metadata : allTorrents) {
            List<PeerNodeInfo> activePeers = activePeersInternal(metadata.fileId());
            SwarmAvailability avail = computeAvailability(metadata, activePeers);
            List<TrackerStatusSnapshot.ActivePeerStatus> peerStatuses = new ArrayList<>(activePeers.size());
            int seeders = 0;
            int leechers = 0;
            int totalChunks = metadata.totalChunks();

            for (PeerNodeInfo peer : activePeers) {
                uniquePeerIds.add(peer.peerId());
                totalActiveEntries++;
                int have = peer.availableChunks().size();
                boolean isSeeder = totalChunks == 0 || have >= totalChunks;
                if (isSeeder) seeders++; else leechers++;
                int pct = totalChunks == 0 ? 100 : (int) Math.round(have * 100.0 / totalChunks);
                long ageMs = Math.max(0L, Duration.between(peer.lastHeartbeat(), now).toMillis());
                long ageSeconds = ageMs / 1000L;
                long remainingMs = Math.max(0L, peerTtl.toMillis() - ageMs);
                long remainingTtlSeconds = (long) Math.ceil(remainingMs / 1000.0);
                peerStatuses.add(new TrackerStatusSnapshot.ActivePeerStatus(
                        peer.peerId(), peer.username(), peer.ipAddress(), peer.tcpPort(),
                        have, totalChunks, pct, isSeeder ? "SEEDER" : "LEECHER",
                        peer.lastHeartbeat(), ageSeconds, remainingTtlSeconds
                ));
            }
            summaries.add(new TrackerStatusSnapshot.TorrentSwarmSummary(
                    metadata, activePeers.size(), seeders, leechers,
                    avail.availability(), avail.unavailableChunks(), peerStatuses
            ));
        }

        var metrics = new TrackerStatusSnapshot.Metrics(
                allTorrents.size(), totalActiveEntries, uniquePeerIds.size(),
                observability.registrations(), observability.heartbeats(),
                observability.swarmQueries(), observability.availabilityQueries(),
                observability.stoppedLeaves(), observability.prunedDeadPeers(),
                observability.conflicts()
        );
        return new TrackerStatusSnapshot(
                observability.startedAt(), now, uptimeSeconds,
                peerTtl.toSeconds(), pruneIntervalMs,
                metrics, summaries, observability.recentEvents()
        );
    }

    @Scheduled(fixedDelayString = "${tracker.swarm.prune-ms:5000}")
    public void scheduledPrune() {
        pruneDeadPeers();
    }

    public int pruneDeadPeers() {
        int removed = 0;
        for (var swarmEntry : swarms.entrySet()) {
            String fileId = swarmEntry.getKey();
            var swarm = swarmEntry.getValue();
            for (var entry : swarm.entrySet()) {
                PeerNodeInfo current = entry.getValue();
                if (!isAlive(current) && swarm.remove(entry.getKey(), current)) {
                    removed++;
                    Duration age = Duration.between(current.lastHeartbeat(), clock.instant());
                    observability.recordPruned(torrents.get(fileId), fileId, current, age, peerTtl);
                }
            }
        }
        return removed;
    }

    private List<PeerNodeInfo> activePeersInternal(String fileId) {
        var swarm = swarms.get(fileId);
        if (swarm == null) return List.of();
        return swarm.values().stream()
                .filter(this::isAlive)
                .sorted(Comparator.comparing(PeerNodeInfo::peerId))
                .toList();
    }

    private static SwarmAvailability computeAvailability(TorrentMetadata metadata, List<PeerNodeInfo> activePeers) {
        int[] counts = new int[metadata.totalChunks()];
        for (PeerNodeInfo peer : activePeers) {
            for (int chunkIndex : peer.availableChunks()) {
                if (chunkIndex >= 0 && chunkIndex < counts.length) counts[chunkIndex]++;
            }
        }
        List<Integer> availability = new ArrayList<>(counts.length);
        List<Integer> unavailable = new ArrayList<>();
        for (int i = 0; i < counts.length; i++) {
            availability.add(counts[i]);
            if (counts[i] == 0) unavailable.add(i);
        }
        return new SwarmAvailability(metadata.fileId(), availability, unavailable);
    }

    private boolean isAlive(PeerNodeInfo peer) {
        return !Duration.between(peer.lastHeartbeat(), clock.instant()).minus(peerTtl).isPositive();
    }
}
