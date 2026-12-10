package com.aibrain.chat;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * What an agent's turn changed in the project, without touching the user's git state: before and
 * after the turn the working tree (untracked files included, .gitignore respected) is written as a
 * git tree through a temporary index ({@code GIT_INDEX_FILE}); the turn's changes are the diff of the
 * two trees. The user's index, branch and files are never changed (only revert writes files, and only
 * when asked). Not a git project: no snapshots, no changes shown.
 */
final class TurnGit {

    record Stat(int files, int added, int removed) {}

    /** Result of a git command: exit code and output (stdout; stderr when it failed). */
    record Out(int exit, String text) {}

    /** The working tree of {@code root} as a git tree id, or null (not git, or git failed). */
    static String snapshot(Path root) {
        Path tmp = null;
        try {
            if (!Files.exists(root.resolve(".git"))) return null;
            Out idx = git(root, null, null, "rev-parse", "--git-path", "index");
            if (idx.exit() != 0) return null;
            Path index = root.resolve(idx.text().strip());
            tmp = Files.createTempFile("aibrain-turn-index", "");
            // Start from the real index: git then hashes only the files that differ from it.
            if (Files.exists(index)) Files.copy(index, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            else Files.delete(tmp);
            Map<String, String> env = Map.of("GIT_INDEX_FILE", tmp.toString());
            if (git(root, env, null, "add", "-A", "--", ".").exit() != 0) return null;
            Out tree = git(root, env, null, "write-tree");
            return tree.exit() == 0 && !tree.text().isBlank() ? tree.text().strip() : null;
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

    static Stat stat(Path root, String before, String after) throws Exception {
        Out o = git(root, null, null, "diff", "--numstat", "--no-renames", before, after);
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

    /** The unified diff of the turn, at most {@code max} characters. */
    static String diff(Path root, String before, String after, int max) throws Exception {
        Out o = git(root, null, null, "diff", "--no-color", "--no-ext-diff", "--no-renames", before, after);
        if (o.exit() != 0) throw new IllegalStateException(o.text());
        String d = o.text();
        return d.length() <= max ? d : d.substring(0, max) + "\n… (diff scurtat: " + d.length() + " caractere)\n";
    }

    /**
     * Undo the turn's changes in the working tree: its diff applied in reverse. Checked first, so a
     * file changed since (by the user or a later turn) makes it refuse without writing anything.
     * Returns null when done, else why not (Romanian).
     */
    static String revert(Path root, String before, String after) throws Exception {
        // As bytes: a file that is not UTF-8 must reach git apply unchanged.
        Raw d = raw(root, null, null, "diff", "--binary", "--no-ext-diff", "--no-renames", before, after);
        if (d.exit() != 0) return "nu am putut citi modificările: " + d.err().strip();
        if (d.out().length == 0) return "turul nu a modificat nimic";
        Out check = out(raw(root, null, d.out(), "apply", "-R", "--check", "-"));
        if (check.exit() != 0)
            return "fișierele s-au schimbat între timp, nu pot anula automat:\n" + check.text().strip();
        Out apply = out(raw(root, null, d.out(), "apply", "-R", "-"));
        return apply.exit() == 0 ? null : "anularea a eșuat: " + apply.text().strip();
    }

    static Out git(Path root, Map<String, String> env, String stdin, String... args) throws Exception {
        return out(raw(root, env, stdin == null ? null : stdin.getBytes(StandardCharsets.UTF_8), args));
    }

    record Raw(int exit, byte[] out, String err) {}

    private static Out out(Raw r) {
        String o = new String(r.out(), StandardCharsets.UTF_8);
        return new Out(r.exit(), r.exit() == 0 ? o : r.err() + o);
    }

    static Raw raw(Path root, Map<String, String> env, byte[] stdin, String... args) throws Exception {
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
        try (InputStream in = p.getInputStream()) { out = in.readAllBytes(); }
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return new Raw(-1, new byte[0], "git nu a răspuns în 120 s");
        }
        errReader.join(2000);
        return new Raw(p.exitValue(), out, err.toString(StandardCharsets.UTF_8));
    }

    private TurnGit() {}
}
