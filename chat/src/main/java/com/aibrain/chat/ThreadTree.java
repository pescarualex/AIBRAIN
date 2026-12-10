package com.aibrain.chat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The git worktree of a topic thread: its own directory and branch, so threads of one project work
 * side by side without touching each other's files. The project's main thread keeps the project's
 * own checkout. Branch {@code aibrain/<subject>-<thread>}, made from the project's HEAD, in
 * {@code ~/.aibrain/worktrees/<project>-<thread>} (outside the project: nothing untracked in it).
 * Commit, "bring main in" and merge are the thread's own git actions; they refuse cleanly
 * (merge never leaves the project's checkout half-merged).
 */
public final class ThreadTree {

    /** Where the thread stands: its branch against the project's current branch. */
    public record Status(String branch, String base, int dirty, int ahead, int behind) {}

    static Path dir(Path root, long thread) {
        Path name = root.getFileName();
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".aibrain", "worktrees",
            (name == null ? "proiect" : name.toString()) + "-" + thread);
    }

    /** "aibrain/cache-nou-7": the topic in plain ASCII, then the thread id (unique). */
    static String branch(String topic, long thread) {
        String s = Normalizer.normalize(topic, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
            .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (s.length() > 40) s = s.substring(0, 40).replaceAll("-+$", "");
        return "aibrain/" + (s.isEmpty() ? "fir" : s) + "-" + thread;
    }

    /** The project is a git work tree (with at least one commit to branch from). */
    static boolean usable(Path root) throws Exception {
        return Files.exists(root.resolve(".git")) && TurnGit.git(root, null, null, "rev-parse", "--verify", "-q", "HEAD").exit() == 0;
    }

    /** The thread's worktree at {@code dir} on {@code branch}, made when missing. */
    static Path ensure(Path root, Path dir, String branch) throws Exception {
        if (Files.exists(dir.resolve(".git"))) return dir;
        TurnGit.git(root, null, null, "worktree", "prune");
        Files.createDirectories(dir.getParent());
        boolean exists = TurnGit.git(root, null, null, "show-ref", "--verify", "--quiet", "refs/heads/" + branch).exit() == 0;
        TurnGit.Out o = exists
            ? TurnGit.git(root, null, null, "worktree", "add", dir.toString(), branch)
            : TurnGit.git(root, null, null, "worktree", "add", "-b", branch, dir.toString(), "HEAD");
        if (o.exit() != 0) throw new IllegalStateException("nu am putut crea worktree-ul firului: " + o.text().strip());
        return dir;
    }

    static String base(Path root) throws Exception {
        TurnGit.Out o = TurnGit.git(root, null, null, "rev-parse", "--abbrev-ref", "HEAD");
        return o.exit() == 0 ? o.text().strip() : "HEAD";
    }

    static int dirty(Path work) throws Exception {
        TurnGit.Out o = TurnGit.git(work, null, null, "status", "--porcelain");
        if (o.exit() != 0) throw new IllegalStateException(o.text().strip());
        int n = 0;
        for (String l : o.text().split("\n")) if (!l.isBlank()) n++;
        return n;
    }

    static Status status(Path root, Path work, String branch) throws Exception {
        String base = base(root);
        int ahead = 0, behind = 0;
        TurnGit.Out c = TurnGit.git(root, null, null, "rev-list", "--left-right", "--count", base + "..." + branch);
        if (c.exit() == 0) {
            String[] p = c.text().strip().split("\\s+");
            if (p.length == 2) {
                behind = Integer.parseInt(p[0]);
                ahead = Integer.parseInt(p[1]);
            }
        }
        return new Status(branch, base, dirty(work), ahead, behind);
    }

    /** Commit everything in the worktree; returns the short hash. */
    static String commit(Path work, String message) throws Exception {
        if (message == null || message.isBlank()) throw new IllegalArgumentException("scrie mesajul commit-ului");
        if (dirty(work) == 0) throw new IllegalStateException("nimic de comis: worktree-ul firului nu are modificări");
        TurnGit.Out a = TurnGit.git(work, null, null, "add", "-A");
        if (a.exit() != 0) throw new IllegalStateException("git add: " + a.text().strip());
        TurnGit.Out c = TurnGit.git(work, null, null, "commit", "-q", "-m", message.strip());
        if (c.exit() != 0) throw new IllegalStateException("commit-ul a eșuat: " + c.text().strip());
        return TurnGit.git(work, null, null, "rev-parse", "--short", "HEAD").text().strip();
    }

    private static List<String> conflicts(Path dir) throws Exception {
        List<String> out = new ArrayList<>();
        for (String l : TurnGit.git(dir, null, null, "diff", "--name-only", "--diff-filter=U").text().split("\n"))
            if (!l.isBlank()) out.add(l.strip());
        return out;
    }

    /**
     * Bring the project's branch into the thread's. A conflict stays in the worktree (only this
     * thread's files), for an agent to resolve; returns what happened (Romanian).
     */
    static String update(Path root, Path work) throws Exception {
        if (dirty(work) > 0) throw new IllegalStateException("fă întâi commit: worktree-ul firului are modificări necomise");
        String base = base(root);
        if (TurnGit.git(work, null, null, "merge-base", "--is-ancestor", base, "HEAD").exit() == 0)
            return "firul avea deja tot din " + base;
        TurnGit.Out m = TurnGit.git(work, null, null, "merge", "--no-edit", base);
        if (m.exit() == 0) return "am adus " + base + " în fir";
        List<String> c = conflicts(work);
        if (c.isEmpty()) throw new IllegalStateException("merge-ul a eșuat: " + m.text().strip());
        return "conflicte la aducerea lui " + base + " în fir, rămase de rezolvat în worktree: " + String.join(", ", c);
    }

    /**
     * Merge the thread's branch into the project's current branch, in the project's checkout. On a
     * conflict nothing stays changed there (merge --abort): the thread brings main in first.
     */
    static String merge(Path root, Path work, String branch) throws Exception {
        if (dirty(work) > 0) throw new IllegalStateException("fă întâi commit: worktree-ul firului are modificări necomise");
        String base = base(root);
        if (base.equals(branch)) throw new IllegalStateException("proiectul e chiar pe branch-ul firului");
        TurnGit.Out m = TurnGit.git(root, null, null, "merge", "--no-edit", branch);
        if (m.exit() == 0) return "am făcut merge la " + branch + " în " + base;
        List<String> c = conflicts(root);
        TurnGit.git(root, null, null, "merge", "--abort");
        if (c.isEmpty()) throw new IllegalStateException("merge-ul în " + base + " a eșuat: " + m.text().strip());
        throw new IllegalStateException("conflicte cu " + base + " (" + String.join(", ", c) + "); proiectul a rămas cum era. "
            + "Apasă „Aduce " + base + "” și cere agentului să rezolve conflictele în fir.");
    }

    private ThreadTree() {}
}
