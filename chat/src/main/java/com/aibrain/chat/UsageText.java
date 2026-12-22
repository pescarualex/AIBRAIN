package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.AgentUsage;
import com.aibrain.chat.ChatEngine.Window;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Romanian wording for agent usage, shared by the terminal (/status) and the desktop panel. */
public final class UsageText {

    /** 1234 → "1,2k", 1000000 → "1M". */
    public static String tokens(long n) {
        if (n < 1000) return String.valueOf(n);
        if (n < 1_000_000) return trim(n / 1000.0) + "k";
        return trim(n / 1_000_000.0) + "M";
    }

    private static String trim(double v) {
        String s = v >= 100 ? String.format(Locale.ROOT, "%.0f", v) : String.format(Locale.ROOT, "%.1f", v);
        return (s.endsWith(".0") ? s.substring(0, s.length() - 2) : s).replace('.', ',');
    }

    /** Share of the context window in use, 0..1, or -1 when unknown. */
    public static double contextShare(AgentUsage u) {
        if (u == null || u.last() == null || u.last().contextWindow() <= 0) return -1;
        return Math.min(1, (double) u.last().contextUsed() / u.last().contextWindow());
    }

    public static String context(AgentUsage u) {
        if (u == null || u.last() == null || u.last().contextUsed() <= 0) return "context necunoscut";
        String used = tokens(u.last().contextUsed());
        double share = contextShare(u);
        return share < 0 ? used + " tokeni în context"
            : used + " / " + tokens(u.last().contextWindow()) + " (" + Math.round(share * 100) + "%)";
    }

    public static String session(AgentUsage u) {
        if (u == null) return "";
        String s = u.sessionTurns() + (u.sessionTurns() == 1 ? " tur" : " tururi") + " · "
            + tokens(u.sessionInput()) + " in / " + tokens(u.sessionOutput()) + " out";
        if (u.sessionCost() > 0) s += String.format(Locale.ROOT, " · ≈\u00a0$%.2f", u.sessionCost());
        return s;
    }

    /** "5 ore" / "săptămânal" / "N min". */
    public static String windowName(Window w) {
        if (w.windowMinutes() <= 0) return "plan";
        if (w.windowMinutes() == 300) return "5 ore";
        if (w.windowMinutes() == 10080) return "săptămânal";
        if (w.windowMinutes() % 1440 == 0) return w.windowMinutes() / 1440 + " zile";
        if (w.windowMinutes() % 60 == 0) return w.windowMinutes() / 60 + " ore";
        return w.windowMinutes() + " min";
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY_TIME = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.forLanguageTag("ro"));

    /** When the window resets, in local time: "14:30" today, else "joi 10:00". */
    public static String resets(Window w) {
        if (w.resetsAt() <= 0) return "";
        var at = Instant.ofEpochSecond(w.resetsAt()).atZone(ZoneId.systemDefault());
        boolean today = at.toLocalDate().equals(java.time.LocalDate.now(ZoneId.systemDefault()));
        return (today ? TIME : DAY_TIME).format(at);
    }

    /** "42%", or that it is not known. */
    public static String percent(Window w) { return w.usedPercent() == null ? "necunoscut" : Math.round(w.usedPercent()) + "%"; }

    public static String window(Window w) {
        String r = resets(w);
        return windowName(w) + " " + percent(w) + (r.isEmpty() ? "" : " (resetare " + r + ")");
    }

    /** One line for /status. */
    public static String line(String agent, AgentUsage u) {
        String name = agent.equals("claude") ? "Claude" : "Codex";
        if (u == null) return name + ": încă niciun tur măsurat";
        StringBuilder b = new StringBuilder(name);
        if (u.last() != null && u.last().model() != null) b.append(" · ").append(u.last().model());
        b.append(" · context ").append(context(u)).append(" · sesiune: ").append(session(u));
        var limits = u.last() == null ? null : u.last().limits();
        if (limits != null) {
            b.append(" · limite plan:");
            if (limits.primary() != null) b.append(' ').append(window(limits.primary()));
            if (limits.secondary() != null) b.append(", ").append(window(limits.secondary()));
        }
        return b.toString();
    }

    private UsageText() {}
}
