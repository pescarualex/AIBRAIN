package com.aibrain.desktop;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Typed routing in the Chat tab's message box: the live recipient and Tab completion. */
class ChatRoutingTest {

    @Test
    void recipientIsReadFromTheTypedPrefix() {
        assertEquals("claude", ChatPane.target("@claude propune ceva"));
        assertEquals("codex", ChatPane.target("@Codex"));
        assertEquals("both", ChatPane.target("@both, ce riscuri?"));
        assertNull(ChatPane.target("@claudex nu"));
        assertNull(ChatPane.target("fără destinatar"));
    }

    @Test
    void tabCompletesStartedNames() {
        assertEquals("@claude ", ChatPane.complete("@", true));
        assertEquals("@claude ", ChatPane.complete("@c", true));
        assertEquals("@codex ", ChatPane.complete("@co", true));
        assertEquals("@both ", ChatPane.complete("@B", true));
        assertEquals("@claude ", ChatPane.complete("@claude", true));
        assertNull(ChatPane.complete("@x", true));
    }

    @Test
    void tabSwitchesAnExistingRecipientAndKeepsTheMessage() {
        assertEquals("@codex verifică #12", ChatPane.complete("@claude verifică #12", true));
        assertEquals("@both verifică", ChatPane.complete("@codex verifică", true));
        assertEquals("@claude verifică", ChatPane.complete("@both verifică", true));
        assertEquals("@both verifică", ChatPane.complete("@claude verifică", false));
        assertEquals("@codex ", ChatPane.complete("@claude ", true));
    }

    @Test
    void tabAddsARecipientToAPlainMessage() {
        assertEquals("@claude rulează testele", ChatPane.complete("rulează testele", true));
        assertEquals("@both rulează", ChatPane.complete("rulează", false));
        assertEquals("@claude ", ChatPane.complete("", true));
    }
}
