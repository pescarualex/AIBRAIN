package com.aibrain.chat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a thread's turns changed in the project: measured around each turn (git snapshots before and
 * after), stored with the answer, shown as a diff, and undone alone ({@code revert}) or with every
 * later turn ({@code rewind}).
 */
final class TurnChanges {

    private final ChatStore store;
    private final long thread;
    private final Path workdir;
    private final TurnFiles files;

    TurnChanges(ChatStore store, long thread, Path workdir, TurnFiles files) {
        this.store = store;
        this.thread = thread;
        this.workdir = workdir;
        this.files = files;
    }

    /** A finished turn's changes and its diff, to save with the answer; the diff is null when it is too big to keep. */
    record Turn(ChatEngine.Changes changes, byte[] diff) {}

    /**
     * The turn's changes: the project now against {@code before}; null when nothing changed (or not
     * git). Big untracked files are left out of both sides; the ones the turn made big are listed.
     */
    Turn measure(TurnGit.Snap before, boolean overlap) {
        if (before == null) return null;
        TurnGit.Snap after = TurnGit.snapshot(workdir);
        if (after == null) return null;
        // Left out on either side; the turn's are those it created, changed (size, time) or deleted.
        java.util.Set<String> out = new java.util.TreeSet<>(before.big().keySet());
        out.addAll(after.big().keySet());
        List<String> big = new ArrayList<>();
        for (String p : out)
            if (!java.util.Objects.equals(before.big().get(p), after.big().get(p))) big.add(p);
        if (after.tree().equals(before.tree()) && big.isEmpty()) return null;
        try {
            TurnGit.Stat st = TurnGit.stat(workdir, before.tree(), after.tree(), out);
            byte[] diff = null;
            if (TurnFiles.maxDiff == TurnFiles.FAIL) throw new OutOfMemoryError("test");
            try {
                diff = TurnGit.diffBytes(workdir, before.tree(), after.tree(), out, TurnFiles.maxDiff);
            } catch (TurnGit.TooBig e) {
                // The numbers are kept; the diff is read from git when asked for, while its objects last.
            }
            if (st.files() == 0 && big.isEmpty()) return null;
            return new Turn(new ChatEngine.Changes(before.tree(), after.tree(), st.files(), st.added(), st.removed(), overlap, false,
                null, List.copyOf(big)), diff);
        } catch (Exception e) {
            return null;
        }
    }

    /** Store the turn's changes with answer #reply and save its diff; returns them as shown. */
    ChatEngine.Changes save(int reply, Turn turn) {
        if (turn == null) return null;
        ChatEngine.Changes ch = turn.changes();
        try {
            store.saveChanges(thread, reply, ch);
        } catch (Exception e) {
            System.err.println("aibrain-chat: modificările turului nu au fost salvate: " + e.getMessage());
            return null;
        }
        try {
            files.save(reply, ch, turn.diff());
        } catch (Exception e) {
            System.err.println("aibrain-chat: diff-ul turului nu a fost salvat: " + e.getMessage());
        }
        return files.withSaved(reply, ch);
    }

    private ChatEngine.Changes stored(int seq) throws Exception {
        ChatEngine.Changes ch = files.withSaved(seq, store.changes(thread, seq - 1, seq).get(seq));
        if (ch == null) throw new IllegalStateException("răspunsul #" + seq + " nu are modificări înregistrate");
        return ch;
    }

    /** The unified diff of what the turn answered by #seq changed in the project. */
    String diff(int seq) throws Exception {
        ChatEngine.Changes ch = stored(seq);
        return TurnGit.shown(files.read(seq, ch, workdir), 400_000);
    }

    /**
     * Undo in the project what the turn answered by #seq changed (its diff in reverse), only when
     * those files have not changed since. A marker in the thread records it, and the agents see it
     * as history. Throws with the reason (Romanian) when it cannot.
     */
    ChatEngine.Entry revert(int seq) throws Exception {
        ChatEngine.Changes ch = stored(seq);
        if (ch.reverted()) throw new IllegalStateException("modificările turului #" + seq + " au fost deja anulate");
        if (!Agenda.projectRuns(workdir).isEmpty())
            throw new ChatEngine.BusyException("Așteaptă să termine agenții (de pe toate firele proiectului) înainte de a anula modificări.");
        String why = TurnGit.revert(workdir, files.read(seq, ch, workdir));
        if (why != null) throw new IllegalStateException(why);
        String text = "Utilizatorul a anulat modificările făcute în proiect de răspunsul #" + seq
            + " (" + ch.files() + (ch.files() == 1 ? " fișier" : " fișiere") + ")"
            + (ch.big().isEmpty() ? "." : "; fișierele mari, neincluse în diff, au rămas: " + String.join(", ", ch.big()) + ".");
        int marker = store.atomically(() -> {
            store.markReverted(thread, seq);
            return store.append(thread, ChatStore.SYSTEM, ChatEngine.REVERT, null, "ok", text, null);
        });
        return new ChatEngine.Entry(marker, ChatStore.SYSTEM, ChatEngine.REVERT, null, true, text, null);
    }


    /**
     * Back to the project as it was before message #{@code before}: the changes of every later turn
     * not undone yet are undone, newest first. When one cannot be undone (its files changed since),
     * the ones already undone are put back and nothing changes. One line in the thread records it.
     */
    ChatEngine.Rewind rewind(int before) throws Exception {
        if (!Agenda.projectRuns(workdir).isEmpty())
            throw new ChatEngine.BusyException("Așteaptă să termine agenții (de pe toate firele proiectului) înainte de a reveni.");
        Map<Integer, ChatEngine.Changes> all = store.changes(thread, before, Integer.MAX_VALUE);
        List<Integer> seqs = new ArrayList<>();
        for (Map.Entry<Integer, ChatEngine.Changes> e : all.entrySet()) if (!e.getValue().reverted()) seqs.add(e.getKey());
        seqs.sort(java.util.Comparator.reverseOrder());
        if (seqs.isEmpty()) throw new IllegalStateException("nicio modificare de anulat după #" + before);
        // Every diff first: a missing one stops it before any file changes.
        Map<Integer, byte[]> diffs = new HashMap<>();
        for (int s : seqs) diffs.put(s, files.read(s, files.withSaved(s, all.get(s)), workdir));
        List<Integer> undone = new ArrayList<>();
        for (int s : seqs) {
            byte[] d = diffs.get(s);
            String why = d.length == 0 ? null : TurnGit.revert(workdir, d);   // empty: only big files, nothing to undo
            if (why == null) {
                undone.add(s);
                continue;
            }
            List<Integer> stuck = new ArrayList<>();
            for (int i = undone.size() - 1; i >= 0; i--)
                if (TurnGit.apply(workdir, diffs.get(undone.get(i))) != null) stuck.add(undone.get(i));
            throw new IllegalStateException("nu pot anula modificările răspunsului #" + s + ": " + why
                + (stuck.isEmpty() ? (undone.isEmpty() ? "" : "\nCele anulate deja au fost puse la loc; proiectul a rămas cum era.")
                    : "\nATENȚIE: nu am putut pune la loc modificările răspunsurilor " + refs(stuck) + "; verifică proiectul."));
        }
        java.util.Set<String> big = new java.util.TreeSet<>();
        // The big files are kept next to the saved diff, not in the database: read them from there, as revert does.
        for (int s : undone) big.addAll(files.withSaved(s, all.get(s)).big());
        List<Integer> asc = new ArrayList<>(undone);
        java.util.Collections.sort(asc);
        String text = "Utilizatorul a revenit la starea proiectului de dinainte de #" + before
            + ": a anulat, de la cel mai nou, modificările răspunsurilor " + refs(asc)
            + (big.isEmpty() ? "." : "; fișierele mari, neincluse în diff, au rămas: " + String.join(", ", big) + ".");
        int marker = store.atomically(() -> {
            for (int s : asc) store.markReverted(thread, s);
            return store.append(thread, ChatStore.SYSTEM, ChatEngine.REVERT, null, "ok", text, null);
        });
        return new ChatEngine.Rewind(new ChatEngine.Entry(marker, ChatStore.SYSTEM, ChatEngine.REVERT, null, true, text, null), asc);
    }

    private static String refs(List<Integer> seqs) {
        List<String> out = new ArrayList<>();
        for (int s : seqs) out.add("#" + s);
        return String.join(", ", out);
    }
}
