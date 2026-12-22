package com.aibrain.chat;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Whether work a turn left unfinished goes on by itself. Pure rules over the work's state: a few times, inside a
 * budget, only when the last turn says there is more the agent can do. Everything else stops and says what it needs.
 */
final class Recovery {

    enum Move { GO_ON, ESCALATE, STOP }

    /** {@code reason}: for the user (Romanian); null when there is nothing to say (the work is done, or was not left open). */
    record Next(Move move, String reason) {}

    /** {@code times}: automatic continuations per piece of work, 0 = never; {@code tokens}: its budget over all turns. */
    record Limits(int times, long tokens) {}

    static final int TIMES = 3;
    static final long TOKENS = 1_500_000;
    /** Of a plan's window: above it the next turn could hit the provider's own limit. */
    static final double QUOTA = 95;
    /** Turns without progress before the work moves up a step, or stops. */
    static final int STALLED = 2;

    /** What cannot be taken back; the user repeats it, not AIBRAIN. */
    private static final Pattern DESTRUCTIVE = Pattern.compile("\\brm\\s+-\\w*[rf]|reset --hard|push\\s+(?:.*\\s)?(?:-f\\b|--force)|\\bdrop\\s+(?:table|database)|\\bdelete\\s+from\\b|\\btruncate\\s+table|\\bmkfs|\\bdd\\s+if="
        + "|git\\s+clean\\s+-\\w*f|branch\\s+-D|\\bkubectl\\s+delete|terraform\\s+destroy|virsh\\s+(?:undefine|destroy|snapshot-revert)", Pattern.CASE_INSENSITIVE);

    static boolean destructive(List<ChatEngine.Step> steps) {
        return steps.stream().anyMatch(s -> s.kind().equals("run") && DESTRUCTIVE.matcher(s.text()).find());
    }

    /**
     * After a turn. {@code quota}: the fullest window of the provider's plan, in percent, or null; {@code canClimb}: there
     * is a step between what ran and the user's own model; {@code destructive}: the turn ran something that cannot be undone.
     */
    static Next next(Assignment a, Limits limits, Double quota, boolean canClimb, boolean destructive) {
        if (a.outcome == TurnOutcome.State.AWAITING_APPROVAL || a.outcome == TurnOutcome.State.BLOCKED)
            return new Next(Move.STOP, "Lucrarea " + (a.outcome == TurnOutcome.State.BLOCKED ? "e blocată" : "așteaptă acordul tău")
                + (a.needs == null ? "; agentul nu a spus exact de ce are nevoie" : ": " + a.needs) + ".");
        if (a.outcome != TurnOutcome.State.PARTIAL || a.ending != TurnOutcome.Ending.FINAL_ANSWER || !a.open()) return new Next(Move.STOP, null);
        String left = a.remaining == null ? "" : " Rămâne: " + a.remaining + ".";
        if (limits.times() <= 0) return new Next(Move.STOP, null);
        if (destructive) return new Next(Move.STOP, "Nu continui singur: turul a rulat o comandă care nu se poate anula." + left + " Scrie „continuă” după ce verifici.");
        if (a.background) return new Next(Move.STOP, "Nu continui singur: agentul spune că o comandă încă rulează" + (a.running == null ? "" : " (" + a.running + ")") + ", iar rezultatul ei nu e cunoscut." + left + " Scrie „continuă” după ce se termină.");
        if (a.unclear) return new Next(Move.STOP, "Nu continui singur: ce a declarat agentul despre starea lucrării se contrazice sau nu e la locul ei." + left + " Scrie „continuă” dacă mai e de lucru.");
        if (a.asks && a.held != null) return new Next(Move.STOP, "Nu continui singur: " + a.held + "." + left + " Scrie-i exact ce aprobi, sau „continuă”.");
        if (a.asks) return new Next(Move.STOP, "Nu continui singur: agentul pomenește un acord care lipsește." + left + " Scrie-i ce aprobi, sau „continuă”.");
        if (a.needs != null && a.stalled > 0) return new Next(Move.STOP, "Mai e doar ce are nevoie de tine: " + a.needs + "." + left);
        if (a.continuations >= limits.times())
            return new Next(Move.STOP, "Am continuat singur de " + a.continuations + " ori și lucrarea tot nu e gata." + left + " Scrie „continuă” ca să meargă mai departe.");
        if (a.tokens >= limits.tokens())
            return new Next(Move.STOP, "Lucrarea a ajuns la bugetul ei de " + limits.tokens() + " tokeni." + left + " „continuă” o reia; /router buget=N îl schimbă.");
        if (quota != null && quota >= QUOTA) return new Next(Move.STOP, "Cota planului e la " + Math.round(quota) + "%: nu continui singur." + left);
        if (a.stalled < STALLED)
            return new Next(Move.GO_ON, a.stalled == 0 ? "lucrarea a înaintat, dar nu e gata" : "lucrarea nu e gata, iar turul nu a adus nimic nou");
        if (a.preferred())
            return new Next(Move.STOP, "Două tururi la rând fără progres pe modelul ales de tine, pe care nu îl schimb singur." + left
                + " Recomand un model sau un efort mai mare: „continuă cu …”.");
        if (canClimb) return new Next(Move.ESCALATE, "două tururi la rând fără progres: urc o treaptă");
        return new Next(Move.STOP, "Două tururi la rând fără progres, deja pe modelul tău." + left + " E nevoie de tine: precizează ce lipsește sau numește un model mai puternic.");
    }

    private Recovery() {}
}
