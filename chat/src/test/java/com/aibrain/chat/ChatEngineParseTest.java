package com.aibrain.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Routing a typed line, commands, and the small value types: no agents, no database. */
class ChatEngineParseTest {

    @Test
    void routesToOneAgent() {
        ChatEngine.Route r = ChatEngine.parse("@claude salut");
        assertEquals(List.of("claude"), r.recipients());
        assertEquals("salut", r.text());
        assertFalse(r.plan());
        r = ChatEngine.parse("@codex fă ceva");
        assertEquals(List.of("codex"), r.recipients());
        assertEquals("fă ceva", r.text());
    }

    @Test
    void bothMeansClaudeThenCodex() {
        ChatEngine.Route r = ChatEngine.parse("@both ce ziceți?");
        assertEquals(List.of("claude", "codex"), r.recipients());
        assertEquals(ChatEngine.AGENTS, r.recipients());
        assertEquals("ce ziceți?", r.text());
    }

    @Test
    void targetIsCaseInsensitiveAndSeparatorsAreDropped() {
        assertEquals(List.of("claude"), ChatEngine.parse("@CLAUDE  text").recipients());
        assertEquals(List.of("codex"), ChatEngine.parse("@Codex: text").recipients());
        assertEquals("text", ChatEngine.parse("@codex, : text").text());
        assertEquals("text", ChatEngine.parse("   @claude text   ").text());
        assertEquals(List.of("claude", "codex"), ChatEngine.parse("@BoTh x").recipients());
    }

    @Test
    void textKeepsItsLines() {
        ChatEngine.Route r = ChatEngine.parse("@claude prima\na doua\n\na treia");
        assertEquals("prima\na doua\n\na treia", r.text());
        assertEquals("x", ChatEngine.parse("@claude\nx").text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"salut", "@claude", "@claude   ", "@claude:,", "@claudette salut", "@codexx x", "@bot x",
        "claude salut", "@ claude x", "", "   ", "/plan", "/plan @claude", "/planx @claude x", "x @claude y", "@all x"})
    void notAMessage(String input) {
        assertNull(ChatEngine.parse(input), input);
    }

    @Test
    void planMode() {
        ChatEngine.Route r = ChatEngine.parse("/plan @claude cum facem cache-ul?");
        assertTrue(r.plan());
        assertEquals(List.of("claude"), r.recipients());
        assertEquals("cum facem cache-ul?", r.text());
        r = ChatEngine.parse("  /plan\n@both  propune  ");
        assertTrue(r.plan());
        assertEquals(List.of("claude", "codex"), r.recipients());
        assertEquals("propune", r.text());
        assertFalse(ChatEngine.parse("@claude /plan nu e plan").plan());
        assertEquals("/plan nu e plan", ChatEngine.parse("@claude /plan nu e plan").text());
    }

    @Test
    void routeConstructors() {
        ChatEngine.Route r = ChatEngine.Route.to("BOTH", "  t  ");
        assertEquals(List.of("claude", "codex"), r.recipients());
        assertEquals("t", r.text());
        assertFalse(r.plan());
        assertFalse(new ChatEngine.Route(List.of("codex"), "x").plan());
        assertEquals(List.of("codex"), ChatEngine.Route.to("Codex", "x").recipients());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/check", "/check ./gradlew test", "  /check off  ", "!git status", "!", " !ls"})
    void commands(String input) {
        assertTrue(ChatEngine.isCommand(input), input);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/checkx", "/checks", "@claude !ls", "/new", "/plan @claude x", "check", "x!", "", "/check\tx"})
    void notCommands(String input) {
        assertFalse(ChatEngine.isCommand(input), input);
    }

    @Test
    void agentStatusLines() {
        assertEquals("claude: sesiune abc, istoric livrat până la #7",
            new ChatEngine.AgentStatus("claude", "abc", 7).describe());
        assertEquals("codex: sesiune nouă la următorul mesaj (după #3)",
            new ChatEngine.AgentStatus("codex", null, 3).describe());
        assertEquals("codex: fără sesiune", new ChatEngine.AgentStatus("codex", null, 0).describe());
        assertEquals("claude: sesiune s, istoric livrat până la #0", new ChatEngine.AgentStatus("claude", "s", 0).describe());
    }

    @Test
    void threadLabels() {
        assertEquals("Simbo", new ChatEngine.ThreadInfo(1, "p", "", "/home/a/Simbo", "t", 0).label());
        assertEquals("Simbo · cache", new ChatEngine.ThreadInfo(1, "p", "cache", "/home/a/Simbo", "t", 0).label());
        assertEquals("/", new ChatEngine.ThreadInfo(1, "p", "", "/", "t", 0).label());
        assertEquals("/ · x", new ChatEngine.ThreadInfo(1, "p", "x", "/", "t", 0).label());
    }

    @Test
    void entryKinds() {
        ChatEngine.Entry u = new ChatEngine.Entry(1, "user", "claude,codex", null, true, "t", null);
        assertTrue(u.isUser());
        assertFalse(u.isSystem());
        assertTrue(u.isBoth());
        assertEquals(List.of(), u.steps());
        assertNull(u.changes());
        ChatEngine.Entry s = new ChatEngine.Entry(2, ChatStore.SYSTEM, "check", null, true, "t", null);
        assertTrue(s.isSystem());
        assertFalse(s.isUser());
        assertFalse(s.isBoth());
        ChatEngine.Entry a = new ChatEngine.Entry(3, "claude", "user", 1, true, "t", "n",
            List.of(new ChatEngine.Step("read", "x")));
        assertEquals(List.of(new ChatEngine.Step("read", "x")), a.steps());
        assertNull(a.changes());
        assertFalse(a.isUser());
        assertFalse(a.isBoth());
    }

    @Test
    void constants() {
        assertEquals(List.of("claude", "codex"), ChatEngine.AGENTS);
        assertEquals("plan", ChatEngine.PLAN);
        assertTrue(ChatEngine.PLAN_NOTE.startsWith("[PLAN MODE]"));
        assertTrue(ChatEngine.PLAN_NOTE.endsWith("\n\n"));
        assertEquals(400, ChatEngine.MAX_STEPS);
        assertEquals(90, ChatEngine.KEEP_DIFFS.toDays());
        assertEquals(20_000_000, ChatEngine.MAX_SAVED_DIFF);
        assertEquals("revert", ChatEngine.REVERT);
        assertEquals("check", ChatEngine.CHECK);
        assertEquals("setting", ChatEngine.SETTING);
        assertEquals("git", ChatEngine.GIT);
    }
}
