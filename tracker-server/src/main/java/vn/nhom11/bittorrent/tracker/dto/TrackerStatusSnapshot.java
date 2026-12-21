package vn.nhom11.bittorrent.tracker.dto;

import vn.nhom11.bittorrent.shared.TorrentMetadata;
import java.time.Instant;
import java.util.List;

/** Read-only control-plane snapshot powering the Tracker Console and /api/tracker/status. */
public record TrackerStatusSnapshot(
        Instant startedAt,
        Instant now,
        long uptimeSeconds,
        long peerTtlSeconds,
        long pruneIntervalMs,
        Metrics metrics,
        List<TorrentSwarmSummary> torrents,
        List<TrackerEvent> recentEvents
) {
    public TrackerStatusSnapshot {
        torrents = List.copyOf(torrents);
        recentEvents = List.copyOf(recentEvents);
    }

    public record Metrics(
            int totalTorrents,
            int totalActivePeerEntries,
            int uniqueActivePeers,
            long registrations,
            long heartbeats,
            long swarmQueries,
            long availabilityQueries,
            long stoppedLeaves,
            long prunedDeadPeers,
            long conflicts
    ) {}

    public record TorrentSwarmSummary(
            TorrentMetadata metadata,
            int activePeerCount,
            int seederCount,
            int leecherCount,
            List<Integer> availability,
            List<Integer> unavailableChunks,
            List<ActivePeerStatus> peers
    ) {
        public TorrentSwarmSummary {
            availability = List.copyOf(availability);
            unavailableChunks = List.copyOf(unavailableChunks);
            peers = List.copyOf(peers);
        }
    }

    public record ActivePeerStatus(
            String peerId,
            String username,
            String ipAddress,
            int tcpPort,
            int availableChunkCount,
            int totalChunks,
            int percentComplete,
            String role,
            Instant lastHeartbeat,
            long ageSeconds,
            long remainingTtlSeconds
    ) {}
}
