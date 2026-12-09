package com.aibrain.chat;

import java.util.Locale;

/**
 * Terminal styling. Colors are used only when the chat runs in a terminal; redirected
 * output gets plain text. AIBRAIN_CHAT_COLOR=always|never overrides, and NO_COLOR is honored.
 */
final class Style {

    static final String RESET = "\u001b[0m";
    static final String CLAUDE = "\u001b[1;97;48;5;52m";   // bold white on dark red
    static final String CODEX = "\u001b[1;97;48;5;17m";    // bold white on dark blue
    static final String ERROR = "\u001b[1;31m";            // bold red, default background

    static final boolean ENABLED = enabled();

    private static boolean enabled() {
        String mode = System.getenv().getOrDefault("AIBRAIN_CHAT_COLOR", "auto").toLowerCase(Locale.ROOT);
        if (mode.equals("always")) return true;
        if (mode.equals("never")) return false;
        if (System.getenv("NO_COLOR") != null) return false;
        if ("dumb".equals(System.getenv("TERM"))) return false;
        return System.console() != null;
    }

    static String header(String agent, String text) {
        if (!ENABLED) return "───" + text + "───";
        return (agent.equals("claude") ? CLAUDE : CODEX) + text + RESET;
    }

    static String error(String text) {
        return ENABLED ? ERROR + text + RESET : text;
    }

    private Style() {}
}
