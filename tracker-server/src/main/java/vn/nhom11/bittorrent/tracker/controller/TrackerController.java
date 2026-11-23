package vn.nhom11.bittorrent.tracker.controller;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.tracker.service.TrackerService;
import java.util.List;

/** Student 1 — Central Tracker & Directory Server REST API. */
@RestController
@RequestMapping("/api/tracker")
public class TrackerController {
    private final TrackerService tracker;

    public TrackerController(TrackerService tracker) {
        this.tracker = tracker;
    }

    @PostMapping("/torrents")
    @ResponseStatus(HttpStatus.CREATED)
    public TorrentMetadata register(@RequestBody TorrentMetadata metadata,
                                    @RequestParam String peerId,
                                    @RequestParam(required = false, defaultValue = "") String username,
                                    @RequestParam String ipAddress,
                                    @RequestParam int tcpPort) {
        return tracker.register(metadata, peerId, username.isBlank() ? peerId : username, ipAddress, tcpPort);
    }

    @GetMapping("/torrents")
    public List<TorrentMetadata> list() {
        return tracker.list();
    }

    @GetMapping("/torrents/{fileId}")
    public TorrentMetadata get(@PathVariable String fileId) {
        return tracker.get(fileId);
    }

    @PostMapping("/heartbeat")
    public PeerNodeInfo heartbeat(@RequestBody HeartbeatRequest request) {
        return tracker.heartbeat(request);
    }

    @GetMapping("/swarm/{fileId}")
    public List<PeerNodeInfo> swarm(@PathVariable String fileId) {
        return tracker.swarm(fileId);
    }

    @GetMapping("/availability/{fileId}")
    public SwarmAvailability availability(@PathVariable String fileId) {
        return tracker.availability(fileId);
    }
}
