package com.aibrain.chat;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * What an agent's turn changed in the project, without touching the user's git state: before and
 * after the turn the working tree (untracked files included, .gitignore respected) is written as a
 * git tree through a temporary index ({@code GIT_INDEX_FILE}); the turn's changes are the diff of the
 * two trees. The user's index, branch and files are never changed (only revert writes files, and only
 * when asked). Not a git project: no snapshots, no changes shown.
 *
 * <p>The snapshots' objects go to a store of their own, {@code .git/aibrain-objects}, which reads
 * the project's objects as an alternate: the project's {@code .git/objects} does not grow, and its
 * {@code git gc} never sees them. They are needed only until the turn's diff is saved (see
 * ChatEngine), so the store keeps them two days. Untracked files bigger than {@link #maxFile()}
 * are left out of the snapshots (and so of the diff and of undo); the turn lists them.
 */
final class TurnGit {

    record Stat(int files, int added, int removed) {}

    /** Result of a git command: exit code and output (stdout; stderr when it failed). */
    record Out(int exit, String text) {}

    /** A snapshot: its tree, and the untracked files left out for their size (path -> size and time). */
    record Snap(String tree, Map<String, String> big) {}

    /** Untracked files above this size are not snapshotted (AIBRAIN_TURN_MAX_FILE, bytes; 5 MB). */
    static long maxFile() {
        try {
            String v = System.getenv("AIBRAIN_TURN_MAX_FILE");
            if (v != null && !v.isBlank()) return Long.parseLong(v.strip());
        } catch (NumberFormatException ignore) {
            // the default
        }
        return 5_000_000L;
    }

    /** How long the snapshot store keeps an object (a turn is long over by then). */
    static final Duration KEEP_OBJECTS = Duration.ofDays(2);

    /** Last cleanup of each store, so it runs at most once a day per project and process. */
    private static final Map<Path, Instant> CLEANED = new ConcurrentHashMap<>();

    /**
     * The environment that points git at the snapshot store: written there, read from it and from
     * the project's own objects. Null when not a git project.
     */
    static Map<String, String> objects(Path root) throws Exception {
        if (!Files.exists(root.resolve(".git"))) return null;
        Out common = git(root, null, null, "rev-parse", "--git-common-dir");
        if (common.exit() != 0) return null;
        Path dir = root.resolve(common.text().strip()).toAbsolutePath().normalize();
        Path store = dir.resolve("aibrain-objects");
        Files.createDirectories(store);
        clean(store);
        Map<String, String> env = new HashMap<>();
        env.put("GIT_OBJECT_DIRECTORY", store.toString());
        env.put("GIT_ALTERNATE_OBJECT_DIRECTORIES", dir.resolve("objects").toString());
        return env;
    }

    /** Drop the store's objects not written (git freshens what it reuses) for {@link #KEEP_OBJECTS}. */
    private static void clean(Path store) {
        Instant now = Instant.now();
        Instant last = CLEANED.get(store);
        if (last != null && last.isAfter(now.minus(Duration.ofDays(1)))) return;
        CLEANED.put(store, now);
        Thread t = new Thread(() -> {
            FileTime limit = FileTime.from(now.minus(KEEP_OBJECTS));
            try (Stream<Path> s = Files.walk(store)) {
                s.filter(Files::isRegularFile).forEach(f -> {
                    try {
                        if (Files.getLastModifiedTime(f).compareTo(limit) < 0) Files.delete(f);
                    } catch (Exception ignore) {
                        // in use or gone
                    }
                });
            } catch (Exception ignore) {
                // nothing to clean
            }
        }, "aibrain-turn-objects");
        t.setDaemon(true);
        t.start();
    }

    /** The working tree of {@code root} as a git tree, or null (not git, or git failed). */
    static Snap snapshot(Path root) {
        Path tmp = null;
        try {
            Map<String, String> objects = objects(root);
            if (objects == null) return null;
            Out idx = git(root, null, null, "rev-parse", "--git-path", "index");
            if (idx.exit() != 0) return null;
            Path index = root.resolve(idx.text().strip());
            tmp = Files.createTempFile("aibrain-turn-index", "");
            // Start from the real index: git then hashes only the files that differ from it.
            if (Files.exists(index)) Files.copy(index, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            else Files.delete(tmp);
            Map<String, String> env = new HashMap<>(objects);
            env.put("GIT_INDEX_FILE", tmp.toString());
            Map<String, String> big = new java.util.TreeMap<>();
            Out untracked = git(root, env, null, "ls-files", "-z", "--others", "--exclude-standard");
            if (untracked.exit() != 0) return null;
            long max = maxFile();
            for (String p : untracked.text().split("\0")) {
                if (p.isEmpty() || p.endsWith("/")) continue;   // "dir/": a nested repository, added as a link
                Path f = root.resolve(p);
                if (Files.isRegularFile(f) && Files.size(f) > max)
                    big.put(p, Files.size(f) + ":" + Files.getLastModifiedTime(f).toMillis());
            }
            StringBuilder spec = new StringBuilder(".\0");
            for (String p : big.keySet()) spec.append(":(exclude,literal)").append(p).append('\0');
            if (git(root, env, spec.toString(), "add", "-A", "--pathspec-from-file=-", "--pathspec-file-nul").exit() != 0)
                return null;
            Out tree = git(root, env, null, "write-tree");
            return tree.exit() == 0 && !tree.text().isBlank() ? new Snap(tree.text().strip(), big) : null;
        } catch (Exception e) {
            return null;
        } finally {
            try {
                if (tmp != null) Files.deleteIfExists(tmp);
            } catch (Exception ignore) {
                // temp file: the system cleans it
            }
        }
    }

    /** Pathspecs that leave out {@code exclude} (nothing, when empty). */
    private static List<String> without(String[] args, Collection<String> exclude) {
        List<String> a = new ArrayList<>(List.of(args));
        if (exclude != null && !exclude.isEmpty()) {
            a.add("--");
            for (String p : exclude) a.add(":(exclude,literal)" + p);
        }
        return a;
    }

    static Stat stat(Path root, String before, String after, Collection<String> exclude) throws Exception {
        Out o = git(root, objects(root), null,
            without(new String[]{"diff", "--numstat", "--no-renames", before, after}, exclude).toArray(String[]::new));
        if (o.exit() != 0) throw new IllegalStateException(o.text());
        int files = 0, added = 0, removed = 0;
        for (String l : o.text().split("\n")) {
            String[] p = l.split("\t");
            if (p.length < 3) continue;
            files++;
            if (!p[0].equals("-")) added += Integer.parseInt(p[0]);
            if (!p[1].equals("-")) removed += Integer.parseInt(p[1]);
        }
        return new Stat(files, added, removed);
    }

    /** A git command wrote more than its caller can hold. */
    static final class TooBig extends IllegalStateException {
        TooBig(long max) { super("peste " + max / 1_000_000 + " MB"); }
    }

    /**
     * The turn's diff as bytes, binary files included: what is saved, shown and undone. {@link TooBig}
     * above {@code max}: a turn that deletes a build cache has a diff of gigabytes, more than an array holds.
     */
    static byte[] diffBytes(Path root, String before, String after, Collection<String> exclude, int max) throws Exception {
        Raw d = raw(root, objects(root), null, max,
            without(new String[]{"diff", "--binary", "--no-color", "--no-ext-diff", "--no-renames", before, after}, exclude)
                .toArray(String[]::new));
        if (d.exit() != 0) throw new IllegalStateException(d.err().strip());
        return d.out();
    }

    /** A unified diff for display: at most {@code max} characters. */
    static String shown(byte[] diff, int max) {
        String d = new String(diff, StandardCharsets.UTF_8);
        return d.length() <= max ? d : d.substring(0, max) + "\n… (diff scurtat: " + d.length() + " caractere)\n";
    }

    /**
     * Undo a turn: its saved diff applied in reverse. Checked first, so a file changed since (by
     * the user or a later turn) makes it refuse without writing anything. Returns null when done,
     * else why not (Romanian).
     */
    static String revert(Path root, byte[] diff) throws Exception {
        if (diff.length == 0) return "turul nu a modificat nimic";
        // As bytes: a file that is not UTF-8 must reach git apply unchanged.
        Out check = out(raw(root, null, diff, "apply", "-R", "--check", "-"));
        if (check.exit() != 0)
            return "fișierele s-au schimbat între timp, nu pot anula automat:\n" + check.text().strip();
        Out apply = out(raw(root, null, diff, "apply", "-R", "-"));
        return apply.exit() == 0 ? null : "anularea a eșuat: " + apply.text().strip();
    }

    /** Apply a turn's diff again (forward), only when it fits cleanly; null when done, else why not. */
    static String apply(Path root, byte[] diff) throws Exception {
        if (diff.length == 0) return null;
        Out check = out(raw(root, null, diff, "apply", "--check", "-"));
        if (check.exit() != 0) return check.text().strip();
        Out apply = out(raw(root, null, diff, "apply", "-"));
        return apply.exit() == 0 ? null : apply.text().strip();
    }

    static Out git(Path root, Map<String, String> env, String stdin, String... args) throws Exception {
        return out(raw(root, env, stdin == null ? null : stdin.getBytes(StandardCharsets.UTF_8), args));
    }

    record Raw(int exit, byte[] out, String err) {}

    private static Out out(Raw r) {
        String o = new String(r.out(), StandardCharsets.UTF_8);
        return new Out(r.exit(), r.exit() == 0 ? o : r.err() + o);
    }

    /** What any other git command may write (a list of files, a message). */
    private static final int MAX_OUT = 500_000_000;

    static Raw raw(Path root, Map<String, String> env, byte[] stdin, String... args) throws Exception {
        return raw(root, env, stdin, MAX_OUT, args);
    }

    private static Raw raw(Path root, Map<String, String> env, byte[] stdin, int max, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-c");
        cmd.add("core.quotepath=off");
        for (String a : args) cmd.add(a);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(root.toFile());
        if (env != null) pb.environment().putAll(env);
        Process p = pb.start();
        Thread writer = new Thread(() -> {
            try (OutputStream os = p.getOutputStream()) {
                if (stdin != null) os.write(stdin);
            } catch (Exception ignore) {
                // git closed stdin
            }
        });
        writer.setDaemon(true);
        writer.start();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread errReader = new Thread(() -> {
            try (InputStream in = p.getErrorStream()) { in.transferTo(err); } catch (Exception ignore) { /* ended */ }
        });
        errReader.setDaemon(true);
        errReader.start();
        byte[] out;
        try (InputStream in = p.getInputStream()) {
            out = in.readNBytes(max);
            if (out.length == max && in.read() >= 0) {
                p.destroyForcibly();
                throw new TooBig(max);
            }
        }
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return new Raw(-1, new byte[0], "git nu a răspuns în 120 s");
        }
        errReader.join(2000);
        return new Raw(p.exitValue(), out, err.toString(StandardCharsets.UTF_8));
    }

    private TurnGit() {}
}
