package vn.nhom11.bittorrent.peer.repository;

import vn.nhom11.bittorrent.shared.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Owns local files and publishes only fully written, verified chunks. */
public final class ChunkStore implements AutoCloseable {
    private final Path root;
    private final Map<String, StoredFile> files = new ConcurrentHashMap<>();
    private boolean closed;

    public ChunkStore(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
        try (var directories = Files.list(this.root)) {
            for (Path directory : directories.filter(Files::isDirectory).toList()) {
                Path metadataPath = directory.resolve("metadata.torrent.json");
                if (!Files.isRegularFile(metadataPath)) continue;
                try {
                    var metadata = TorrentGenerator.read(metadataPath);
                    if (!directory.getFileName().toString().equals(metadata.fileId())) continue;
                    prepare(metadata, Files.exists(directory.resolve("published")));
                } catch (IOException | IllegalArgumentException error) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                            "Cannot recover " + directory.getFileName() + ": " + error.getMessage());
                }
            }
        }
    }

    public synchronized StoredFile prepare(TorrentMetadata metadata) throws IOException {
        return prepare(metadata, true);
    }

    private synchronized StoredFile prepare(TorrentMetadata metadata, boolean shareable) throws IOException {
        if (closed) throw new IOException("Store is closed");
        StoredFile existing = files.get(metadata.fileId());
        if (existing != null) {
            if (!existing.metadata().equals(metadata)) throw new IOException("Conflicting local metadata");
            if (shareable && !existing.shareable()) existing.announce();
            return existing;
        }
        Path directory = root.resolve(metadata.fileId());
        Files.createDirectories(directory);
        Path path = directory.resolve("content.bin");
        Path metadataPath = directory.resolve("metadata.torrent.json");
        if (Files.exists(metadataPath) && !TorrentGenerator.read(metadataPath).equals(metadata))
            throw new IOException("Conflicting persisted metadata");
        if (!Files.exists(metadataPath)) {
            Path temporary = directory.resolve("metadata.torrent.json.tmp");
            TorrentGenerator.write(metadata, temporary);
            forceAndReplace(temporary, metadataPath);
        }
        boolean newContent = !Files.exists(path);
        if (newContent) {
            Files.createFile(path);
            try (var file = new RandomAccessFile(path.toFile(), "rw")) {
                file.setLength(metadata.fileSize());
            }
        }
        FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE);
        try {
            var entry = new StoredFile(metadata, path, channel, shareable);
            entry.restore(!newContent);
            if (shareable) entry.announce();
            files.put(metadata.fileId(), entry);
            return entry;
        } catch (IOException e) {
            channel.close();
            throw e;
        }
    }

    private static void forceAndReplace(Path temporary, Path target) throws IOException {
        try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException error) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public StoredFile importSeed(Path source, int chunkSize, String trackerUrl) throws IOException {
        return importSeed(source, chunkSize, trackerUrl, true);
    }

    public StoredFile stageSeed(Path source, int chunkSize, String trackerUrl) throws IOException {
        return importSeed(source, chunkSize, trackerUrl, false);
    }

    private StoredFile importSeed(Path source, int chunkSize, String trackerUrl, boolean shareable) throws IOException {
        TorrentMetadata metadata = TorrentGenerator.generate(source, chunkSize, trackerUrl);
        StoredFile entry = prepare(metadata, shareable);
        try (var input = Files.newInputStream(source)) {
            for (int i = 0; i < metadata.totalChunks(); i++)
                entry.writeVerified(i, input.readNBytes(metadata.chunkLength(i)));
            if (input.read() != -1) throw new IOException("Seed changed while importing");
        } catch (IOException | RuntimeException error) {
            try { discardUnpublished(entry); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
        return entry;
    }

    public synchronized void discardUnpublished(StoredFile entry) throws IOException {
        if (entry.shareable() || !files.remove(entry.metadata().fileId(), entry)) return;
        Path directory = entry.path().getParent().normalize();
        if (!directory.startsWith(root) || directory.equals(root)) throw new IOException("Storage path escaped root");
        entry.channel.close();
        deleteDirectoryTree(directory);
    }

    public StoredFile get(String fileId) { return files.get(fileId); }
    public Collection<StoredFile> all() { return files.values().stream().filter(StoredFile::shareable).toList(); }
    public Collection<StoredFile> allStored() { return List.copyOf(files.values()); }

    public synchronized void evict(String fileId) throws IOException {
        StoredFile existing = files.remove(fileId);
        if (existing != null) {
            existing.shareable = false;
            existing.channel.close();
        }
        Path directory = root.resolve(fileId).normalize();
        if (!directory.startsWith(root) || directory.equals(root) || !Files.exists(directory)) return;
        deleteDirectoryTree(directory);
    }

    private static void deleteDirectoryTree(Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        List<Path> paths;
        try (var walk = Files.walk(directory)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path target : paths) {
            deleteWithRetry(target);
        }
    }

    private static void deleteWithRetry(Path target) throws IOException {
        IOException lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                Files.deleteIfExists(target);
                return;
            } catch (FileSystemException error) {
                lastError = error;
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw error;
                }
            }
        }
        if (lastError != null) throw lastError;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        IOException failure = null;
        for (var file : files.values()) {
            try { file.channel.close(); }
            catch (IOException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        }
        if (failure != null) throw failure;
    }

    public static final class StoredFile {
        private final TorrentMetadata metadata;
        private final Path path;
        private final FileChannel channel;
        private final BitSet available = new BitSet();
        private volatile boolean shareable;

        private StoredFile(TorrentMetadata metadata, Path path, FileChannel channel, boolean shareable) {
            this.metadata = metadata;
            this.path = path;
            this.channel = channel;
            this.shareable = shareable;
        }

        public boolean shareable() { return shareable; }

        public synchronized void announce() throws IOException {
            Path marker = path.resolveSibling("published");
            if (!Files.exists(marker)) {
                Path temporary = path.resolveSibling("published.tmp");
                Files.write(temporary, new byte[]{1});
                forceAndReplace(temporary, marker);
            }
            shareable = true;
        }

        public synchronized void stopSharing() throws IOException {
            shareable = false;
            Files.deleteIfExists(path.resolveSibling("published"));
            Files.deleteIfExists(path.resolveSibling("published.tmp"));
        }

        public TorrentMetadata metadata() { return metadata; }
        public Path path() { return path; }

        public synchronized Set<Integer> availableChunks() {
            Set<Integer> result = new HashSet<>();
            available.stream().forEach(result::add);
            return Set.copyOf(result);
        }

        public synchronized boolean complete() { return available.cardinality() == metadata.totalChunks(); }
        public synchronized boolean hasChunk(int index) { return index >= 0 && available.get(index); }

        private void restore(boolean existingContent) throws IOException {
            Path bitfield = path.resolveSibling("bitfield.bin");
            if (Files.exists(bitfield)) {
                try (var input = Files.newInputStream(bitfield)) {
                    available.or(BitSet.valueOf(input.readNBytes((metadata.totalChunks() + 7) / 8)));
                }
                available.clear(metadata.totalChunks(), Math.max(metadata.totalChunks(), available.length()));
            } else if (existingContent) {
                available.set(0, metadata.totalChunks());
            }
            for (int index = available.nextSetBit(0); index >= 0; index = available.nextSetBit(index + 1)) {
                try {
                    if (!Hashing.sha256(readChunk(index)).equals(metadata.chunkHashes().get(index)))
                        available.clear(index);
                } catch (EOFException error) {
                    available.clear(index);
                }
            }
            persist(available);
        }

        private void persist(BitSet bits) throws IOException {
            Path temporary = path.resolveSibling("bitfield.bin.tmp");
            Files.write(temporary, bits.toByteArray());
            forceAndReplace(temporary, path.resolveSibling("bitfield.bin"));
        }

        public synchronized void writeVerified(int index, byte[] bytes) throws IOException {
            if (bytes.length != metadata.chunkLength(index)
                    || !Hashing.sha256(bytes).equals(metadata.chunkHashes().get(index)))
                throw new IOException("Chunk length/hash mismatch");
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            long offset = (long) index * metadata.chunkSize();
            while (buffer.hasRemaining()) {
                int written = channel.write(buffer, offset);
                if (written <= 0) throw new IOException("No progress writing chunk");
                offset += written;
            }
            channel.force(true);
            BitSet next = (BitSet) available.clone();
            next.set(index);
            persist(next);
            available.set(index);
        }

        public byte[] readChunk(int index) throws IOException {
            if (!hasChunk(index)) throw new FileNotFoundException("Chunk not available");
            byte[] bytes = new byte[metadata.chunkLength(index)];
            try (var file = new RandomAccessFile(path.toFile(), "r")) {
                file.seek((long) index * metadata.chunkSize());
                file.readFully(bytes);
            }
            return bytes;
        }
    }
}
