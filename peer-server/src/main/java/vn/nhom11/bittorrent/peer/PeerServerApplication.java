package vn.nhom11.bittorrent.peer;

import vn.nhom11.bittorrent.shared.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Standalone seeder entry point. */
public final class PeerServerApplication {
    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args[0].equals("--help")) {
            System.out.println("Usage: peer-server <file> [--tracker http://localhost:8080] [--port 6881] [--host 127.0.0.1] [--peer-id seeder] [--username seeder] [--torrent path]");
            return;
        }
        Map<String, String> options = new HashMap<>();
        Set<String> names = Set.of("--tracker", "--port", "--host", "--peer-id", "--username", "--torrent");
        for (int i = 1; i < args.length; i += 2) {
            if (!names.contains(args[i]) || i + 1 >= args.length) throw new IllegalArgumentException("Invalid option " + args[i]);
            options.put(args[i], args[i + 1]);
        }
        Path file = Path.of(args[0]);
        String tracker = options.getOrDefault("--tracker", "http://localhost:8080");
        String host = options.getOrDefault("--host", "127.0.0.1");
        String peerId = options.getOrDefault("--peer-id", UUID.randomUUID().toString());
        String username = options.getOrDefault("--username", peerId);
        int port = Integer.parseInt(options.getOrDefault("--port", "6881"));
        TorrentMetadata metadata = options.containsKey("--torrent")
                ? TorrentGenerator.read(Path.of(options.get("--torrent"))) : TorrentGenerator.generate(file, tracker);
        ChunkStore store = ChunkStore.seed(metadata, file);
        var policy = new UploadPolicy(2, Duration.ofSeconds(10), Clock.systemUTC());
        try (var server = new PeerServer(port, store, policy, 8, 32);
             var announcer = new TrackerAnnouncer(store, tracker, peerId, username, host, server.port())) {
            server.start();
            announcer.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { announcer.close(); server.close(); }));
            System.out.println("Serving " + metadata.fileName() + " on " + host + ":" + server.port()
                    + " fileId=" + metadata.fileId());
            new CountDownLatch(1).await();
        }
    }
}
