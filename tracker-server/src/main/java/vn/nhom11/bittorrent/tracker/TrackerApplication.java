package vn.nhom11.bittorrent.tracker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import vn.nhom11.bittorrent.tracker.cli.TorrentCli;
import java.time.Clock;
import java.util.Arrays;

@SpringBootApplication
@EnableScheduling
public class TrackerApplication {
    public static void main(String[] args) {
        if (args.length > 0 && "torrent".equals(args[0])) {
            int exitCode = TorrentCli.run(Arrays.copyOfRange(args, 1, args.length), System.out, System.err);
            if (exitCode != 0) System.exit(exitCode);
            return;
        }
        SpringApplication.run(TrackerApplication.class, args);
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
