package net.lckx.onedrive;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessCameraTest {

    @Test
    void parseSelection_blankMeansAllOrNone() {
        assertEquals(List.of(1, 2, 3), List.copyOf(ProcessCamera.parseSelection("", 3, true)));
        assertEquals(List.of(), List.copyOf(ProcessCamera.parseSelection("", 3, false)));
        assertEquals(List.of(1, 2, 3), List.copyOf(ProcessCamera.parseSelection("all", 3, false)));
    }

    @Test
    void parseSelection_listsAndRanges() {
        assertEquals(List.of(1, 4, 5, 6), List.copyOf(ProcessCamera.parseSelection("1,4-6", 10, true)));
        assertEquals(List.of(3, 7), List.copyOf(ProcessCamera.parseSelection(" 3 7 ", 10, true)));
        assertEquals(List.of(2, 3), List.copyOf(ProcessCamera.parseSelection("3,2,3", 10, true)));
    }

    @Test
    void parseSelection_ignoresOutOfRangeAndGarbage() {
        assertEquals(List.of(2), List.copyOf(ProcessCamera.parseSelection("0,2,99,x", 5, true)));
    }

    @Test
    void listFolders_onlyDatedFoldersWithCounts(@TempDir Path camera) throws Exception {
        Path dated = Files.createDirectories(camera.resolve("20260805 Walibi met Lotte"));
        Files.write(dated.resolve("a.jpg"), new byte[10]);
        Files.write(dated.resolve("b.JPG"), new byte[10]);
        Files.write(dated.resolve("c.mp4"), new byte[30]);
        Files.createDirectories(camera.resolve("2026 vanalles"));
        Files.createDirectories(camera.resolve("klasfotos"));
        Files.writeString(camera.resolve("20250804 note.textClipping"), "x");

        List<ProcessCamera.Folder> folders = ProcessCamera.listFolders(camera);

        assertEquals(1, folders.size());
        assertEquals("20260805 Walibi met Lotte", folders.get(0).name());
        assertEquals(2, folders.get(0).photos());
        assertEquals(1, folders.get(0).videos());
        assertEquals(50, folders.get(0).bytes());
    }
}
