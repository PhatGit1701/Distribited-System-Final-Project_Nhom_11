package vn.nhom11.bittorrent.peer;

import vn.nhom11.bittorrent.shared.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Shared by uploader and downloader. Only verified chunks are advertised. */
public final class ChunkStore {
    private final TorrentMetadata metadata;
    private final Path directory;
    private final Path source;
    private final BitSet verified = new BitSet();

    private ChunkStore(TorrentMetadata metadata, Path directory, Path source) throws IOException {
        this.metadata = Objects.requireNonNull(metadata);
        this.directory = directory;
        this.source = source;
        if (directory != null) Files.createDirectories(directory);
        for (int i = 0; i < metadata.totalChunks(); i++) {
            if (source != null || Files.isRegularFile(chunkPath(i))) {
                try {
                    byte[] bytes = readDisk(i);
                    if (matches(i, bytes)) verified.set(i);
                    else if (source != null) throw new IOException("Source hash mismatch at chunk " + i);
                } catch (IOException e) {
                    if (source != null) throw e;
                }
            }
        }
        if (source != null && Files.size(source) != metadata.fileSize())
            throw new IOException("Source size differs from metadata");
    }

    public static ChunkStore seed(TorrentMetadata metadata, Path source) throws IOException {
        return new ChunkStore(metadata, null, source.toAbsolutePath());
    }

    /** Opens a resumable directory of independently committed chunks. */
    public static ChunkStore open(TorrentMetadata metadata, Path root) throws IOException {
        return new ChunkStore(metadata, root.toAbsolutePath().resolve(metadata.fileId()), null);
    }

    public TorrentMetadata metadata() { return metadata; }
    public synchronized boolean hasVerifiedChunk(int index) {
        return index >= 0 && index < metadata.totalChunks() && verified.get(index);
    }
    public synchronized Set<Integer> availableChunks() {
        Set<Integer> result = new HashSet<>();
        verified.stream().forEach(result::add);
        return Set.copyOf(result);
    }
    public synchronized boolean isComplete() { return verified.cardinality() == metadata.totalChunks(); }

    public byte[] readChunk(int index) throws IOException {
        if (!hasVerifiedChunk(index)) throw new FileNotFoundException("Chunk not available: " + index);
        try {
            byte[] bytes = readDisk(index);
            if (matches(index, bytes)) return bytes;
            throw new IOException("Local chunk hash mismatch: " + index);
        } catch (IOException e) {
            synchronized (this) { verified.clear(index); }
            throw e;
        }
    }

    public void commitVerifiedChunk(int index, byte[] data) throws IOException {
        if (source != null) throw new IOException("Seed source is read-only");
        byte[] copy = data.clone();
        if (!matches(index, copy)) throw new IOException("Chunk hash mismatch: " + index);
        Path temp = Files.createTempFile(directory, "chunk-", ".tmp");
        try {
            Files.write(temp, copy);
            synchronized (this) {
                try {
                    Files.move(temp, chunkPath(index), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, chunkPath(index), StandardCopyOption.REPLACE_EXISTING);
                }
                verified.set(index);
            }
        } finally { Files.deleteIfExists(temp); }
    }

    private boolean matches(int index, byte[] bytes) {
        return index >= 0 && index < metadata.totalChunks()
                && bytes.length == metadata.chunkLength(index)
                && Hashing.sha256(bytes).equals(metadata.chunkHashes().get(index));
    }

    private Path chunkPath(int index) { return directory.resolve(index + ".chunk"); }
    private byte[] readDisk(int index) throws IOException {
        int length = metadata.chunkLength(index);
        if (source == null) {
            Path path = chunkPath(index);
            if (Files.size(path) != length) throw new IOException("Incorrect chunk length");
            return Files.readAllBytes(path);
        }
        ByteBuffer buffer = ByteBuffer.allocate(length);
        try (FileChannel channel = FileChannel.open(source, StandardOpenOption.READ)) {
            long offset = (long) index * metadata.chunkSize();
            while (buffer.hasRemaining()) {
                int n = channel.read(buffer, offset + buffer.position());
                if (n < 0) throw new EOFException("Incomplete source chunk");
            }
        }
        return buffer.array();
    }
}
