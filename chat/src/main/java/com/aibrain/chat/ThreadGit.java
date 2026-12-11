package com.aibrain.chat;

import java.nio.file.Path;

/**
 * The git of a topic thread: its own worktree and branch, committed, brought up to date with the
 * project's branch, and merged back. Each action leaves a line in the thread the agents get as history.
 */
final class ThreadGit {

    private final ChatStore store;
    private final long thread;
    private final Path root;
    private final Path workdir;
    private final String branch;

    ThreadGit(ChatStore store, long thread, Path root, Path workdir, String branch) {
        this.store = store;
        this.thread = thread;
        this.root = root;
        this.workdir = workdir;
        this.branch = branch;
    }

    private void requireWorktree() {
        if (branch == null) throw new IllegalStateException("firul principal nu are branch propriu");
    }

    ThreadTree.Status status() throws Exception {
        requireWorktree();
        return ThreadTree.status(root, workdir, branch);
    }

    /** A line in the thread for a git action: the agents get it as history (as an undo line). */
    private ChatEngine.Entry gitNote(String text) throws Exception {
        int seq = store.append(thread, ChatStore.SYSTEM, ChatEngine.GIT, null, "ok", text, null);
        return new ChatEngine.Entry(seq, ChatStore.SYSTEM, ChatEngine.GIT, null, true, text, null);
    }

    private void requireIdle(boolean project) throws ChatEngine.BusyException {
        if (!Agenda.projectRuns(workdir).isEmpty()) throw new ChatEngine.BusyException("Așteaptă să termine agenții acestui fir.");
        if (project && !Agenda.projectRuns(root).isEmpty())
            throw new ChatEngine.BusyException("Așteaptă să termine agenții de pe firul principal: merge-ul schimbă fișierele lor.");
    }

    ChatEngine.Entry commit(String message) throws Exception {
        requireWorktree();
        requireIdle(false);
        String hash = ThreadTree.commit(workdir, message);
        return gitNote("Commit " + hash + " pe " + branch + ": " + message.strip());
    }

    ChatEngine.Entry update() throws Exception {
        requireWorktree();
        requireIdle(false);
        return gitNote(ThreadTree.update(root, workdir) + ".");
    }

    ChatEngine.Entry merge() throws Exception {
        requireWorktree();
        requireIdle(true);
        return gitNote(ThreadTree.merge(root, workdir, branch) + ".");
    }
}
