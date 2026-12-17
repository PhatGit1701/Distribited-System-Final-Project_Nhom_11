package vn.nhom11.bittorrent.shared;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SafeFileNamesTest {
    @Test void exportNeutralizesTraversalControlsAndWindowsNames() {
        assertEquals(".._.._secret.txt",SafeFileNames.forDownload("../../secret.txt"));
        assertEquals("C__tmp_bad_.txt",SafeFileNames.forDownload("C:\\tmp\\bad?.txt"));
        assertEquals("_CON.txt",SafeFileNames.forDownload("CON.txt"));
        assertEquals("_LPT1",SafeFileNames.forDownload("LPT1. "));
        assertEquals("a__b",SafeFileNames.forDownload("a\r\nb"));
        assertEquals("download",SafeFileNames.forDownload(".."));
        assertEquals("download",SafeFileNames.forDownload(null));
        assertEquals("caf\u00e9.txt",SafeFileNames.forDownload("cafe\u0301.txt"));
        assertTrue(SafeFileNames.forDownload("a".repeat(300)).length()<=200);
    }
    @Test void publishRejectsUnsafeNamesRatherThanSilentlyMovingPaths() {
        for(String name:new String[]{"../x","a\\x","a?b","NUL.txt","foo.","foo ","\r\n",".."})
            assertThrows(IllegalArgumentException.class,()->SafeFileNames.forPublish(name),name);
        assertEquals("caf\u00e9.txt",SafeFileNames.forPublish("cafe\u0301.txt"));
    }
    @Test void truncationCannotCreateEmptyOrReservedNames() {
        assertEquals("download",SafeFileNames.forDownload(".".repeat(200)+"x"));
        assertEquals("_CON",SafeFileNames.forDownload("CON"+" ".repeat(197)+".txt"));
    }
}
