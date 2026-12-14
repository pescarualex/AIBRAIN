package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Adaptive execution through the engine, with the mock CLIs: what each call actually gets. */
class AdaptiveTest extends ChatEngineTestBase {

    private List<String> argv(String agent) throws Exception {
        var mine = calls(agent);
        List<String> out = new ArrayList<>();
        for (JsonNode a : mine.get(mine.size() - 1).path("argv")) out.add(a.asText());
        return out;
    }

    private String prompt(String agent) throws Exception {
        var mine = calls(agent);
        return mine.get(mine.size() - 1).path("stdin").asText();
    }

    private static String after(List<String> args, String flag) {
        int i = args.indexOf(flag);
        return i < 0 ? null : args.get(i + 1);
    }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        return e;
    }

    @Test
    void aReadOnlySessionRunsCheapAndRestrictedUntilItAsksForWork() throws Exception {
        ChatEngine e = adaptive("adaptive-read");
        Heard first = send(e, "@both Ce face README?");
        assertTrue(first.reply("claude").ok());
        List<String> claude = argv("claude"), codex = argv("codex");
        assertEquals("haiku", after(claude, "--model"));
        assertEquals("low", after(claude, "--effort"));
        assertTrue(claude.contains("--strict-mcp-config"));
        assertEquals("gpt-6-luna", after(codex, "-m"));
        assertTrue(codex.contains("mcp_servers.atlassian.enabled=false"), codex.toString());
        assertTrue(codex.contains("multi_agent_v2"), codex.toString());
        for (String agent : List.of("claude", "codex")) assertTrue(prompt(agent).contains(Prompts.ROUTED_HINT + "</aibrain-chat>"), agent);

        send(e, "@both Unde e folosit?");                 // the same model, resumed
        assertEquals("haiku", after(argv("claude"), "--model"));
        assertEquals("gpt-6-luna", after(argv("codex"), "-m"));
        send(e, "@both da");                              // may confirm a proposal: back to the user's model
        assertFalse(argv("claude").contains("--model"));
        assertFalse(argv("claude").contains("--strict-mcp-config"));
        assertFalse(argv("codex").contains("-m"));
        assertFalse(prompt("codex").contains(Prompts.ROUTED_HINT));       // the user's model: the prompt as before
        send(e, "@both Ce mai e acolo?");                 // and it stays there for this session
        assertFalse(argv("claude").contains("--model"));
    }

    @Test
    void workNeedsLowRiskFromTheUserAndACheck() throws Exception {
        ChatEngine e = adaptive("adaptive-work");
        send(e, "@claude adaugă o linie");
        assertFalse(argv("claude").contains("--model"), "risc necunoscut");
        e.command("/task TASK-900 risc=low");
        e.newSessions();
        send(e, "@claude începe");
        assertFalse(argv("claude").contains("--model"), "fără /check");
        e.command("/check true");
        e.newSessions();
        send(e, "@claude începe acum");
        e.awaitChecks();
        assertEquals("sonnet", after(argv("claude"), "--model"));
        send(e, "@claude schimbă și parola");             // high risk: the user's model, never a cheap one
        e.awaitChecks();
        assertFalse(argv("claude").contains("--model"));
    }

    @Test
    void aFailedCheckEscalatesTheNextTurnOnlyOnce() throws Exception {
        ChatEngine e = adaptive("adaptive-gate");
        e.command("/task TASK-901 risc=low");
        e.command("/check false");
        knob("MOCK_EDIT_CLAUDE", "src/nou.txt");
        send(e, "@claude începe");
        e.awaitChecks();
        assertEquals("medium", after(argv("claude"), "--effort"));
        assertEquals(1, calls("claude").size(), "turul nu se reia singur");
        noKnobs();
        send(e, "@claude încă o dată");
        e.awaitChecks();
        assertEquals("sonnet", after(argv("claude"), "--model"));
        assertEquals("high", after(argv("claude"), "--effort"));
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            var rows = s.rows("SELECT escalations FROM chat_turn_metrics WHERE project=? ORDER BY id", e.project());
            assertEquals(List.of(0, 1), rows.stream().map((Map<String, Object> r) -> ((Number) r.get("escalations")).intValue()).toList());
        }
    }

    @Test
    void shadowNeverChangesACallAndASessionIsNotSwitchedMidway() throws Exception {
        ChatEngine e = open(project("adaptive-mid"));
        e.command("/router shadow");
        send(e, "@claude Ce face README?");
        assertFalse(argv("claude").contains("--model"));
        e.command("/router adaptive");
        send(e, "@claude Unde e folosit?");
        assertFalse(argv("claude").contains("--model"), "sesiunea a pornit pe modelul tău");
        e.newSessions();
        send(e, "@claude Ce face README?");
        assertEquals("haiku", after(argv("claude"), "--model"));
        e.command("/router off");
        send(e, "@claude Unde e folosit?");
        assertFalse(argv("claude").contains("--model"));
    }

    @Test
    void aRunThatShowsAnotherServerIsStopped() throws Exception {
        ChatEngine e = adaptive("adaptive-open");
        knob("MOCK_INIT_MCP", "devtrack virtual-lab");
        knob("MOCK_DELAY_CLAUDE", "5");
        Heard h = send(e, "@claude Ce face README?");
        assertFalse(h.reply("claude").ok());
        assertTrue(h.reply("claude").text().contains("virtual-lab"), h.reply("claude").text());
    }
}
