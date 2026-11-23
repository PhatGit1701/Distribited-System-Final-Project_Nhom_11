package vn.nhom11.bittorrent.peer.controller;

import vn.nhom11.bittorrent.peer.dto.PeerView;
import vn.nhom11.bittorrent.peer.dto.NodeInfo;
import vn.nhom11.bittorrent.peer.dto.DownloadRequest;
import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import vn.nhom11.bittorrent.peer.service.NodeService;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.core.io.*;
import vn.nhom11.bittorrent.shared.*;
import java.io.*;
import java.util.*;

@RestController
@RequestMapping("/api/node")
public class NodeController {
    private final NodeService node;

    public NodeController(NodeService node) {
        this.node = node;
    }

    @GetMapping("/status")
    public NodeInfo status(HttpServletRequest request) {
        return node.status(request.getServerPort());
    }

    @GetMapping("/snapshot")
    public NodeEventHub.Snapshot snapshot(HttpServletRequest request) {
        return node.snapshot(request.getServerPort());
    }

    @GetMapping("/torrents")
    public List<TorrentMetadata> torrents() throws IOException {
        return node.torrents();
    }

    @GetMapping("/swarm/{fileId}")
    public List<PeerView> swarm(@PathVariable String fileId) throws IOException {
        return node.swarm(fileId);
    }

    @GetMapping("/availability/{fileId}")
    public SwarmAvailability availability(@PathVariable String fileId) throws IOException {
        return node.availability(fileId);
    }

    @PostMapping(value = "/publish", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public TorrentMetadata publish(@RequestPart("file") MultipartFile file) throws IOException {
        try (InputStream content = file.getInputStream()) {
            return node.publish(file.getOriginalFilename(), content);
        }
    }

    @PostMapping("/downloads")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public NodeEventHub.DownloadView download(@RequestBody DownloadRequest request) throws IOException {
        return node.download(request.fileId());
    }

    @DeleteMapping("/downloads/{fileId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void cancel(@PathVariable String fileId) {
        node.cancel(fileId);
    }

    @GetMapping("/files/{fileId}")
    public ResponseEntity<Resource> file(@PathVariable String fileId) {
        var file = node.file(fileId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(SafeFileNames.forDownload(file.metadata().fileName()), java.nio.charset.StandardCharsets.UTF_8)
                                .build().toString())
                .contentLength(file.metadata().fileSize())
                .body(new FileSystemResource(file.path()));
    }
}
