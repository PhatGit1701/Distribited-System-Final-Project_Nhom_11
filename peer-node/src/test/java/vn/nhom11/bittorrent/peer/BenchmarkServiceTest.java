package vn.nhom11.bittorrent.peer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import vn.nhom11.bittorrent.peer.dto.BenchmarkReport;
import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import vn.nhom11.bittorrent.peer.service.BenchmarkService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class BenchmarkServiceTest {
    @Test void p2pSwarmScalesBetterThanCentralServerAsPeerCountGrows() throws Exception {
        var hub = new NodeEventHub(new DefaultListableBeanFactory().getBeanProvider(SimpMessagingTemplate.class));
        var service = new BenchmarkService(hub);

        // 2 MB file, 4 MB/s per-node upload limit, compare N = 1 and N = 4 concurrent downloaders
        var report = service.run(new BenchmarkReport.Request(2, 4, List.of(1, 4)));

        assertEquals(2, report.fileSizeMb());
        assertEquals(2, report.rows().size());
        assertSame(report, service.latest());

        var single = report.rows().get(0);
        var fourPeers = report.rows().get(1);

        assertEquals(1, single.peers());
        assertEquals(4, fourPeers.peers());
        assertTrue(fourPeers.clientServerMs() > single.clientServerMs() * 2,
                "Client-server time should grow roughly linearly with N");
        assertTrue(fourPeers.p2pMs() < fourPeers.clientServerMs(),
                "P2P swarm must finish faster than Client-Server at N=4 (actual speedup=" + fourPeers.speedup() + "x)");
        assertTrue(fourPeers.speedup() > 1.3,
                "Expected clear speedup > 1.3x at N=4, got " + fourPeers.speedup() + "x");
    }
}
