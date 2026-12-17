package com.aibrain.chat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * The files a thread keeps next to its messages, in {@code ~/.aibrain/turns/<thread>/}: each turn's
 * diff ({@code <seq>.diff}), the big files left out of it ({@code <seq>.big}) and the output of the
 * checks and commands ({@code <seq>.check}, {@code cmd-….check}). Old ones go after {@link #KEEP}.
 */
final class TurnFiles {

    /** Saved diffs are kept this long, then deleted (the turn's buttons then say so). */
    static final Duration KEEP = Duration.ofDays(90);

    /** A saved diff bigger than this is not kept (shown and undone from git while its objects last). */
    static volatile int maxDiff = 20_000_000;   // changed only by tests

    /** For tests: measuring a turn ends with an Error, as running out of memory does. */
    static final int FAIL = -1;

    /** The biggest diff read back from git, to show or undo a turn. */
    private static final int MAX_READ = 200_000_000;

    private static final AtomicBoolean CLEANED = new AtomicBoolean();

    /** Where every thread's files are: ~/.aibrain/turns. */
    static Path root() {
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".aibrain", "turns");
    }

    /** Once per process, in the background: drop the files older than {@link #KEEP}. */
    static void cleanOnce() {
        if (!CLEANED.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> clean(root(), FileTime.from(Instant.now().minus(KEEP))), "aibrain-turn-diffs");
        t.setDaemon(true);
        t.start();
    }

    /** Delete the files under {@code root} last written before {@code limit} (folders stay). */
    static void clean(Path root, FileTime limit) {
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(Files::isRegularFile).forEach(f -> {
                try {
                    if (Files.getLastModifiedTime(f).compareTo(limit) < 0) Files.delete(f);
                } catch (Exception ignore) {
                    // gone
                }
            });
        } catch (Exception ignore) {
            // no files yet
        }
    }

    private final Path dir;

    TurnFiles(long thread) {
        this.dir = root().resolve(String.valueOf(thread));
    }

    Path diff(int seq) { return dir.resolve(seq + ".diff"); }

    Path big(int seq) { return dir.resolve(seq + ".big"); }

    /** Where a check or command writes its output. */
    Path output(String name) { return dir.resolve(name); }

    /** A stored turn's changes with what is saved next to it (null stays null). */
    ChatEngine.Changes withSaved(int seq, ChatEngine.Changes ch) {
        if (ch == null) return null;
        Path d = diff(seq), b = big(seq);
        List<String> big = List.of();
        try {
            if (Files.exists(b))
                big = Files.readAllLines(b, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
        } catch (Exception ignore) {
            // shown without them
        }
        return ch.with(Files.exists(d) ? d.toString() : null, big);
    }

    /** Save answer #seq's diff and its big files; a diff above {@link #maxDiff} (null) is not kept. */
    void save(int seq, ChatEngine.Changes ch, byte[] diff) throws Exception {
        Files.createDirectories(dir);
        // Never keep an older file under this name (a database made anew reuses thread ids).
        if (diff != null) Files.write(diff(seq), diff);
        else Files.deleteIfExists(diff(seq));
        if (!ch.big().isEmpty()) Files.writeString(big(seq), String.join("\n", ch.big()) + "\n");
        else Files.deleteIfExists(big(seq));
    }

    /** The turn's diff: saved with its answer; else from git (in {@code workdir}) while its objects last. */
    byte[] read(int seq, ChatEngine.Changes ch, Path workdir) throws Exception {
        if (ch.file() != null) return Files.readAllBytes(Path.of(ch.file()));
        try {
            return TurnGit.diffBytes(workdir, ch.before(), ch.after(), null, MAX_READ);
        } catch (TurnGit.TooBig e) {
            throw new IllegalStateException("diff-ul turului #" + seq + " e prea mare (" + e.getMessage() + "): nu poate fi arătat sau anulat de aici");
        } catch (IllegalStateException e) {
            throw new IllegalStateException("diff-ul turului #" + seq + " nu mai există (păstrat " + KEEP.toDays() + " de zile)");
        }
    }
}
