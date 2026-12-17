package vn.nhom11.bittorrent.tracker.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.tracker.dto.TrackerStatusSnapshot;
import vn.nhom11.bittorrent.tracker.service.TrackerService;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Student 1 — Central Tracker & Directory Server REST API. */
@RestController
@RequestMapping("/api/tracker")
public class TrackerController {
    private final TrackerService tracker;
    private final ObjectMapper objectMapper;

    public TrackerController(TrackerService tracker, ObjectMapper objectMapper) {
        this.tracker = tracker;
        this.objectMapper = objectMapper;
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

    @GetMapping("/torrents/{fileId}/download")
    public ResponseEntity<byte[]> downloadTorrent(@PathVariable String fileId) throws JsonProcessingException {
        TorrentMetadata metadata = tracker.get(fileId);
        byte[] json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(metadata);
        String filename = SafeFileNames.forDownload(metadata.fileName()) + ".torrent.json";
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString())
                .contentLength(json.length)
                .body(json);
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

    @GetMapping("/status")
    public TrackerStatusSnapshot status() {
        return tracker.statusSnapshot();
    }
}
