package com.aibrain.chat;

import java.util.ArrayList;
import java.util.List;

/** A turn in progress: its message (0 until stored), start time and steps so far. */
final class TurnRun {
    volatile int seq;
    /** Another agent of the thread worked at the same time (its changes may show in this turn's diff). */
    volatile boolean overlap;
    /** The user pressed Stop: nothing goes on after this turn, also when no process ran at that moment. */
    volatile boolean stopped;
    /** Between two turns of the same work: it holds its agent, but touches no file. */
    volatile boolean resting;
    /** Its part of the folder, for the other AIBRAIN processes; null when it has none. */
    volatile Workspace.Hold hold;
    final long start = System.currentTimeMillis();
    final List<ChatEngine.Step> steps = new ArrayList<>();
    int dropped;

    /** The turn is over: the folder no longer counts it. */
    void leave() {
        Workspace.Hold h = hold;
        hold = null;
        if (h != null) h.close();
    }

    synchronized void add(ChatEngine.Step s) {
        if (steps.size() < ChatEngine.MAX_STEPS) steps.add(s); else dropped++;
    }

    /** Put {@code s} in place of the first step, or as the first. */
    synchronized void first(ChatEngine.Step s) {
        if (steps.isEmpty()) steps.add(s); else steps.set(0, s);
    }

    synchronized List<ChatEngine.Step> snapshot() {
        List<ChatEngine.Step> out = new ArrayList<>(steps);
        if (dropped > 0) out.add(new ChatEngine.Step("note", "încă " + dropped + " pași, neafișați"));
        return out;
    }

    /** The steps to keep with the answer: without a last note that is the answer's own beginning. */
    synchronized List<ChatEngine.Step> finished(String answer) {
        List<ChatEngine.Step> out = snapshot();
        if (!out.isEmpty() && answer != null) {
            ChatEngine.Step last = out.get(out.size() - 1);
            String t = last.text().endsWith("…") ? last.text().substring(0, last.text().length() - 1) : last.text();
            // Compared with whitespace collapsed on both sides (a note keeps its lines, older ones were one line).
            t = t.strip().replaceAll("\\s+", " ");
            String a = answer.strip().replaceAll("\\s+", " ");
            if (last.kind().equals("note") && !t.isBlank() && a.startsWith(t.strip())) out.remove(out.size() - 1);
        }
        return out;
    }
}
