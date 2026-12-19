package net.lckx.onedrive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SyncCheckTest {

    @Test
    void compare_sortsFilesIntoUploadJunkAndRemoteOnly() {
        Map<String, Long> local = new TreeMap<>(Map.of(
                "a.jpg", 100L,                       // in sync
                "b_Gent.mp4", 50L,                   // renamed + compressed locally: not on OneDrive yet
                "c.jpg", 70L));                      // changed size (re-encoded) → upload again
        Map<String, Long> remote = new TreeMap<>(Map.of(
                "a.jpg", 100L,
                "b.mp4", 900L,                       // old name, only on OneDrive
                "c.jpg", 300L,
                ".DS_Store", 6L,
                "sub/._x.jpg", 1L));

        SyncCheck.Diff diff = SyncCheck.compare(local, remote);

        assertEquals(1, diff.inSync());
        assertEquals(List.of("b_Gent.mp4", "c.jpg"), diff.toUpload());
        assertEquals(List.of(".DS_Store", "sub/._x.jpg"), diff.junkRemote());
        assertEquals(List.of("b.mp4"), diff.remoteOnly());
    }

    @Test
    void compare_missingRemoteFolderMeansUploadEverything() {
        SyncCheck.Diff diff = SyncCheck.compare(Map.of("a.jpg", 1L), Map.of());
        assertEquals(List.of("a.jpg"), diff.toUpload());
        assertEquals(0, diff.inSync());
    }

    @Test
    void listLocal_skipsJunkAndUsesRelativePaths(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("a.jpg"), new byte[3]);
        Files.write(dir.resolve(".DS_Store"), new byte[1]);
        Files.write(dir.resolve("rename-plan.txt"), new byte[1]);
        Files.createDirectories(dir.resolve("sub"));
        Files.write(dir.resolve("sub/b.mp4"), new byte[5]);

        assertEquals(Map.of("a.jpg", 3L, "sub/b.mp4", 5L), SyncCheck.listLocal(dir));
    }

    @Test
    void isJunkName_coversMacMetadataReportsAndTempFiles() {
        assertTrue(Upload.isJunkName(".DS_Store"));
        assertTrue(Upload.isJunkName("._20260805_105742.jpg"));
        assertTrue(Upload.isJunkName("rename-plan.txt"));
        assertTrue(Upload.isJunkName("clip.mp4.resize.tmp.mp4"));
        assertFalse(Upload.isJunkName("20260805_105742.jpg"));
        assertFalse(Upload.isJunkName("plan.txt"));
    }
}
