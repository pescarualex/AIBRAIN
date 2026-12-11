package com.aibrain.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Dropping old files, directly (in the app it runs once per process, in the background). */
class TurnFilesTest {

    @TempDir
    Path root;

    @Test
    void filesOlderThanTheLimitGoTheRestStay() throws Exception {
        FileTime limit = FileTime.from(Instant.parse("2026-09-01T00:00:00Z"));
        Path old = write("7/2.diff", limit.toInstant().minusSeconds(1));
        Path atLimit = write("7/4.diff", limit.toInstant());
        Path recent = write("8/cmd-1-1.check", limit.toInstant().plusSeconds(3600));
        Path empty = Files.createDirectories(root.resolve("9"));
        Files.setLastModifiedTime(empty, FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
        TurnFiles.clean(root, limit);
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(atLimit));
        assertTrue(Files.exists(recent));
        assertTrue(Files.isDirectory(empty));          // folders are not files to drop
    }

    @Test
    void noFolderYetIsNothingToDo() {
        TurnFiles.clean(root.resolve("nu-exista"), FileTime.from(Instant.now()));
    }

    private Path write(String name, Instant time) throws Exception {
        Path f = root.resolve(name);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "x\n");
        Files.setLastModifiedTime(f, FileTime.from(time));
        return f;
    }
}
