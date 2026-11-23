package vn.nhom11.bittorrent.tracker.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.shared.exception.*;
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

    public TrackerService(Clock clock, @Value("${tracker.swarm.ttl-seconds:20}") long ttlSeconds) {
        this.clock = clock;
        this.peerTtl = Duration.ofSeconds(Math.max(1, ttlSeconds));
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
            throw new AppException(ErrorCode.CONFLICT, "Conflicting metadata for fileId " + metadata.fileId());
        }
        torrents.put(metadata.fileId(), metadata);
        Set<Integer> allChunks = IntStream.range(0, metadata.totalChunks()).boxed().collect(Collectors.toSet());
        String displayName = (username == null || username.isBlank()) ? peerId : username;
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
        String displayName = (r.username() == null || r.username().isBlank()) ? r.peerId() : r.username();
        Instant now = clock.instant();
        var swarm = swarms.computeIfAbsent(r.fileId(), k -> new ConcurrentHashMap<>());
        if ("stopped".equals(r.event())) {
            PeerNodeInfo removed = swarm.remove(r.peerId());
            return removed != null ? removed : new PeerNodeInfo(r.peerId(), displayName, r.ipAddress(), r.tcpPort(), r.availableChunks(), now);
        }
        PeerNodeInfo info = new PeerNodeInfo(r.peerId(), displayName, r.ipAddress(), r.tcpPort(), r.availableChunks(), now);
        swarm.put(r.peerId(), info);
        return info;
    }

    public List<PeerNodeInfo> swarm(String fileId) {
        get(fileId);
        var swarm = swarms.get(fileId);
        if (swarm == null) return List.of();
        return swarm.values().stream()
                .filter(this::isAlive)
                .sorted(Comparator.comparing(PeerNodeInfo::peerId))
                .toList();
    }

    public SwarmAvailability availability(String fileId) {
        TorrentMetadata metadata = get(fileId);
        List<PeerNodeInfo> activePeers = swarm(fileId);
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
        return new SwarmAvailability(fileId, availability, unavailable);
    }

    @Scheduled(fixedDelayString = "${tracker.swarm.prune-ms:5000}")
    public void scheduledPrune() {
        pruneDeadPeers();
    }

    public int pruneDeadPeers() {
        int removed = 0;
        for (var swarm : swarms.values()) {
            for (var entry : swarm.entrySet()) {
                PeerNodeInfo current = entry.getValue();
                if (!isAlive(current) && swarm.remove(entry.getKey(), current)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    private boolean isAlive(PeerNodeInfo peer) {
        return !Duration.between(peer.lastHeartbeat(), clock.instant()).minus(peerTtl).isPositive();
    }
}
