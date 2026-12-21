package vn.nhom11.bittorrent.tracker.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.shared.TorrentGenerator;
import vn.nhom11.bittorrent.shared.TorrentMetadata;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class TorrentCliTest {
    @TempDir Path temp;

    private record Result(int exitCode, String stdout, String stderr) {}

    private static Result exec(String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int code = TorrentCli.run(args,
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        return new Result(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    @Test
    void generatesInspectsAndVerifiesValidAndCorruptedFiles() throws Exception {
        byte[] content = new byte[2500];
        new Random(42).nextBytes(content);
        Path sample = temp.resolve("lecture.bin");
        Files.write(sample, content);
        Path torrent = temp.resolve("lecture.torrent.json");

        // 1. Generate
        Result gen = exec("generate", sample.toString(),
                "--chunk-size", "1024",
                "--tracker", "http://127.0.0.1:8080",
                "--out", torrent.toString());
        assertEquals(0, gen.exitCode(), gen.stderr());
        assertTrue(Files.isRegularFile(torrent));
        assertTrue(gen.stdout().contains("totalChunks : 3"));
        assertTrue(gen.stdout().contains("lastChunk   : 452 bytes"));

        TorrentMetadata parsed = TorrentGenerator.read(torrent);
        assertEquals(3, parsed.totalChunks());
        assertEquals(2500, parsed.fileSize());

        // 2. Inspect
        Result insp = exec("inspect", torrent.toString());
        assertEquals(0, insp.exitCode(), insp.stderr());
        assertTrue(insp.stdout().contains(parsed.fileId()));
        assertTrue(insp.stdout().contains(parsed.chunkHashes().get(2)));

        // 3. Verify intact file -> exit 0
        Result ok = exec("verify", torrent.toString(), sample.toString());
        assertEquals(0, ok.exitCode(), ok.stderr());
        assertTrue(ok.stdout().contains("VERIFIED OK"));
        assertTrue(ok.stdout().contains("3/3 chunks valid"));

        // 4. Flip 1 byte in chunk #1 -> exit 1 and pinpoint chunk #1
        byte[] corrupted = content.clone();
        corrupted[1024 + 50] ^= 0x01;
        Path badFile = temp.resolve("corrupted.bin");
        Files.write(badFile, corrupted);
        Result bad = exec("verify", torrent.toString(), badFile.toString());
        assertEquals(1, bad.exitCode());
        assertTrue(bad.stderr().contains("VERIFICATION FAILED"));
        assertTrue(bad.stderr().contains("[1]"));

        // 5. Truncated file -> exit 1 and report size mismatch
        Path truncated = temp.resolve("truncated.bin");
        Files.write(truncated, java.util.Arrays.copyOf(content, 1500));
        Result trunc = exec("verify", torrent.toString(), truncated.toString());
        assertEquals(1, trunc.exitCode());
        assertTrue(trunc.stderr().contains("Size mismatch"));
        assertTrue(trunc.stderr().contains("1, 2"));
    }

    @Test
    void printsHelpAndRejectsInvalidArguments() {
        Result help = exec("--help");
        assertEquals(0, help.exitCode());
        assertTrue(help.stdout().contains("torrent generate"));

        Result unknown = exec("explode");
        assertEquals(1, unknown.exitCode());
        assertTrue(unknown.stderr().contains("Unknown command"));

        Result missing = exec("inspect", temp.resolve("nope.torrent.json").toString());
        assertEquals(1, missing.exitCode());
        assertTrue(missing.stderr().contains("does not exist"));
    }
}
