package vn.nhom11.bittorrent.peer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.peer.controller.NodeController;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.peer.service.NodeService;
import vn.nhom11.bittorrent.shared.*;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SafeDownloadNameTest {
    @TempDir Path temp;
    @Test void attachmentSanitizesLegacyMetadataNameWithoutChangingIdentity() throws Exception {
        var metadata=new TorrentMetadata(Hashing.fileId("CON?.txt",1,1),"CON?.txt",1,1,1,List.of(Hashing.sha256(new byte[]{1})),"http://localhost");
        try(var store=new ChunkStore(temp)) {
            var file=store.prepare(metadata);file.writeVerified(0,new byte[]{1});
            var service=mock(NodeService.class);when(service.file(metadata.fileId())).thenReturn(file);
            var response=new NodeController(service, mock(vn.nhom11.bittorrent.peer.service.BenchmarkService.class)).file(metadata.fileId());
            assertEquals("CON_.txt",response.getHeaders().getContentDisposition().getFilename());
            assertEquals(metadata.fileId(),file.metadata().fileId());
            assertEquals("CON?.txt",file.metadata().fileName());
            assertEquals("content.bin",file.path().getFileName().toString());
        }
    }
}
