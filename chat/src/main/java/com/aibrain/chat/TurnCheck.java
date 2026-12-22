package com.aibrain.chat;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A project's check command (tests, a build), run with {@code sh -c} in a thread's folder: after a
 * turn that changed files, or by hand ({@code !cmd}). One at a time per folder, so two checks never
 * build the same files at once; Stop ends it like an agent. The whole output goes to a file; the
 * thread gets its last lines.
 */
final class TurnCheck {

    /** How a check ended: its exit code, or why it was stopped (then the code means nothing). */
    record Outcome(int code, String stopped, long ms, String tail) {
        boolean ok() { return stopped == null && code == 0; }
    }

    static final int TAIL_LINES = 40;
    static final int TAIL_CHARS = 4000;
    private static final int TAIL_BYTES = 64 * 1024;

    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private TurnCheck() {}

    /** Longest a check may run, in seconds: AIBRAIN_CHECK_TIMEOUT, 10 minutes by default. */
    static long timeoutSeconds() {
        String v = System.getenv("AIBRAIN_CHECK_TIMEOUT");
        if (v != null) {
            try {
                long s = Long.parseLong(v.strip());
                if (s > 0) return s;
            } catch (NumberFormatException ignore) {
                // the default
            }
        }
        return 600;
    }

    /** Run {@code command} in {@code dir}, its output (stdout and stderr) into {@code out}. */
    static Outcome run(Path dir, String command, Path out) throws IOException, InterruptedException {
        return run(dir, command, out, timeoutSeconds());
    }

    static Outcome run(Path dir, String command, Path out, long timeout) throws IOException, InterruptedException {
        ReentrantLock lock = LOCKS.computeIfAbsent(dir.toAbsolutePath().normalize(), k -> new ReentrantLock(true));
        lock.lockInterruptibly();
        try {
            Files.createDirectories(out.getParent());
            long t0 = System.nanoTime();
            Process p = new ProcessBuilder("sh", "-c", command)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(out.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                .start();
            Agents.track(p);
            try {
                if (!p.waitFor(timeout, TimeUnit.SECONDS)) Agents.stop(p, "timeout după " + timeout + " s");
                if (!p.waitFor(10, TimeUnit.SECONDS)) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                    p.waitFor();
                }
                long ms = (System.nanoTime() - t0) / 1_000_000;
                return new Outcome(p.exitValue(), Agents.stopped(p), ms, tail(out));
            } finally {
                Agents.untrack(p);
                Agents.stopped(p);
            }
        } finally {
            lock.unlock();
        }
    }

    /** The output's last lines (at most {@link #TAIL_LINES}, {@link #TAIL_CHARS}), without terminal colours. */
    static String tail(Path out) {
        try (RandomAccessFile f = new RandomAccessFile(out.toFile(), "r")) {
            long len = f.length();
            int n = (int) Math.min(len, TAIL_BYTES);
            byte[] b = new byte[n];
            f.seek(len - n);
            f.readFully(b);
            String s = new String(b, StandardCharsets.UTF_8)
                .replaceAll("\u001B\\[[0-9;?]*[ -/]*[@-~]", "")
                .replace("\r\n", "\n");
            // A progress line rewritten with \r: keep what it said last.
            StringBuilder lines = new StringBuilder();
            for (String line : s.split("\n", -1)) {
                int cr = line.lastIndexOf('\r');
                lines.append(cr >= 0 ? line.substring(cr + 1) : line).append('\n');
            }
            String[] all = lines.toString().strip().split("\n");
            int from = Math.max(0, all.length - TAIL_LINES);
            if (n < len && from == 0) from = 1;   // the first line may be cut in the middle
            String t = String.join("\n", java.util.Arrays.copyOfRange(all, from, all.length));
            return t.length() > TAIL_CHARS ? "…" + t.substring(t.length() - TAIL_CHARS) : t;
        } catch (IOException e) {
            return "";
        }
    }

    /** "42 s" or "3 min 5 s". */
    static String duration(long ms) {
        long s = Math.round(ms / 1000.0);
        return s < 60 ? s + " s" : s / 60 + " min" + (s % 60 == 0 ? "" : " " + s % 60 + " s");
    }
}
