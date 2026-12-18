package vn.nhom11.bittorrent.tracker.cli;

import vn.nhom11.bittorrent.shared.Hashing;
import vn.nhom11.bittorrent.shared.TorrentGenerator;
import vn.nhom11.bittorrent.shared.TorrentMetadata;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Student 1 — Standalone .torrent metadata CLI utility.
 * Supports generating, inspecting, and verifying .torrent.json files directly from the command line.
 */
public final class TorrentCli {
    private static final String DEFAULT_TRACKER_URL = "http://localhost:8080";

    private TorrentCli() {}

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage(out);
            return 0;
        }
        try {
            return switch (args[0]) {
                case "generate" -> generate(args, out);
                case "inspect" -> inspect(args, out);
                case "verify" -> verify(args, out, err);
                default -> {
                    err.println("ERROR: Unknown command '" + args[0] + "'. Use --help for usage.");
                    yield 1;
                }
            };
        } catch (IllegalArgumentException | IOException e) {
            err.println("ERROR: " + e.getMessage());
            return 1;
        }
    }

    private static int generate(String[] args, PrintStream out) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: torrent generate <input-file> [--chunk-size <bytes>] [--tracker <url>] [--out <path>]");
        }
        Path input = Path.of(args[1]);
        if (!Files.isRegularFile(input)) {
            throw new IllegalArgumentException("Input file does not exist: " + input);
        }
        int chunkSize = TorrentMetadata.DEFAULT_CHUNK_SIZE;
        String trackerUrl = DEFAULT_TRACKER_URL;
        Path output = Path.of(input.toString() + ".torrent.json");

        for (int i = 2; i < args.length; i++) {
            String opt = args[i];
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("Missing value for option " + opt);
            }
            String val = args[++i];
            switch (opt) {
                case "--chunk-size" -> chunkSize = Integer.parseInt(val);
                case "--tracker" -> trackerUrl = val;
                case "--out" -> output = Path.of(val);
                default -> throw new IllegalArgumentException("Unknown option: " + opt);
            }
        }

        TorrentMetadata metadata = TorrentGenerator.generate(input, chunkSize, trackerUrl);
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        TorrentGenerator.write(metadata, output);

        out.println("GENERATED .torrent metadata:");
        printSummary(metadata, out);
        out.println("  output      : " + output.toAbsolutePath().normalize());
        return 0;
    }

    private static int inspect(String[] args, PrintStream out) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: torrent inspect <file.torrent.json> [--all]");
        }
        Path torrentPath = Path.of(args[1]);
        boolean showAll = args.length >= 3 && "--all".equals(args[2]);
        if (!Files.isRegularFile(torrentPath)) {
            throw new IllegalArgumentException("Torrent file does not exist: " + torrentPath);
        }
        TorrentMetadata metadata = TorrentGenerator.read(torrentPath);
        out.println("INSPECT .torrent metadata:");
        printSummary(metadata, out);
        int total = metadata.totalChunks();
        out.println("  chunkHashes : (" + total + " total)");
        for (int i = 0; i < total; i++) {
            if (!showAll && total > 12 && i >= 6 && i < total - 2) {
                if (i == 6) out.println("    ... (" + (total - 8) + " more chunks; pass --all to print every hash)");
                continue;
            }
            out.printf("    [%04d] (%7d B) %s%n", i, metadata.chunkLength(i), metadata.chunkHashes().get(i));
        }
        return 0;
    }

    private static int verify(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 3) {
            throw new IllegalArgumentException("Usage: torrent verify <file.torrent.json> <local-file>");
        }
        Path torrentPath = Path.of(args[1]);
        Path localFile = Path.of(args[2]);
        if (!Files.isRegularFile(torrentPath)) {
            throw new IllegalArgumentException("Torrent file does not exist: " + torrentPath);
        }
        if (!Files.isRegularFile(localFile)) {
            throw new IllegalArgumentException("Local file does not exist: " + localFile);
        }

        TorrentMetadata metadata = TorrentGenerator.read(torrentPath);
        long actualSize = Files.size(localFile);
        boolean sizeMatches = (actualSize == metadata.fileSize());
        List<Integer> failedChunks = new ArrayList<>();
        int verified = 0;

        try (InputStream in = Files.newInputStream(localFile)) {
            for (int i = 0; i < metadata.totalChunks(); i++) {
                int expectedLen = metadata.chunkLength(i);
                byte[] chunk = in.readNBytes(expectedLen);
                if (chunk.length != expectedLen) {
                    failedChunks.add(i);
                    continue;
                }
                String actualHash = Hashing.sha256(chunk);
                if (actualHash.equals(metadata.chunkHashes().get(i))) {
                    verified++;
                } else {
                    failedChunks.add(i);
                }
            }
            if (in.read() != -1) {
                sizeMatches = false;
            }
        }

        if (sizeMatches && failedChunks.isEmpty()) {
            out.printf("VERIFIED OK: \"%s\" (%d/%d chunks valid, %d bytes, fileId=%s)%n",
                    metadata.fileName(), verified, metadata.totalChunks(), actualSize, metadata.fileId());
            return 0;
        }
        err.printf("VERIFICATION FAILED: \"%s\"%n", metadata.fileName());
        if (!sizeMatches) {
            err.printf("  Size mismatch: expected=%d bytes, actual=%d bytes%n", metadata.fileSize(), actualSize);
        }
        if (!failedChunks.isEmpty()) {
            err.printf("  Corrupted/missing chunks (%d/%d): %s%n",
                    failedChunks.size(), metadata.totalChunks(), failedChunks);
        }
        return 1;
    }

    private static void printSummary(TorrentMetadata metadata, PrintStream out) {
        out.println("  fileName    : " + metadata.fileName());
        out.println("  fileId      : " + metadata.fileId());
        out.println("  fileSize    : " + metadata.fileSize() + " bytes");
        out.println("  chunkSize   : " + metadata.chunkSize() + " bytes");
        out.println("  totalChunks : " + metadata.totalChunks());
        if (metadata.totalChunks() > 0) {
            out.println("  lastChunk   : " + metadata.chunkLength(metadata.totalChunks() - 1) + " bytes");
        }
        out.println("  trackerUrl  : " + metadata.trackerUrl());
    }

    private static void printUsage(PrintStream out) {
        out.println("Student 1 — BitTorrent-Lite .torrent Metadata CLI");
        out.println("Usage:");
        out.println("  java -jar tracker-server.jar torrent generate <input-file> [--chunk-size 262144] [--tracker http://localhost:8080] [--out <path>]");
        out.println("  java -jar tracker-server.jar torrent inspect  <file.torrent.json> [--all]");
        out.println("  java -jar tracker-server.jar torrent verify   <file.torrent.json> <local-file>");
    }
}
