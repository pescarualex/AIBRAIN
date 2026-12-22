package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-1440. A plan percentage the CLI did not give is unknown, everywhere the same; it is never 0%. */
class QuotaTest extends ChatEngineTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** One turn that leaves work, on this quota; {@code first}, {@code second}: the raw JSON of each percentage, "-" for a field left out. */
    private ChatEngine turn(String agent, String first, String second, String how) throws Exception {
        ChatEngine e = open(project("quota-" + agent + Math.abs((first + second + how).hashCode())));
        e.command("/router adaptive");
        e.command("/check true");
        e.command("/router continuari=1");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        knob("MOCK_SAY_" + agent.toUpperCase(), "Am făcut parserul.\\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"exportul\",\"needs\":\"\"}");
        String rates = agent.equals("codex")
            ? "{\"primary\":{" + field("used_percent", first) + "\"window_minutes\":300,\"resets_at\":1796843043},\"secondary\":{" + field("used_percent", second) + "\"window_minutes\":10080,\"resets_at\":1796910084}}"
            : "{\"status\":\"allowed\",\"unifiedWindows\":{\"five_hour\":{" + field("utilization", share(first)) + "\"resetsAt\":1796843043},\"seven_day\":{" + field("utilization", share(second)) + "\"resetsAt\":1796910084}}}";
        knob("MOCK_RATES_" + agent.toUpperCase(), how + rates);
        send(e, "@" + agent + " repară exportul");
        return e;
    }

    private static String field(String name, String value) { return value.equals("-") ? "" : "\"" + name + "\":" + value + ","; }

    /** Claude gives shares, Codex percentages. */
    private static String share(String percent) {
        return percent.matches("-?[\\d.]+") ? new java.math.BigDecimal(percent).movePointLeft(2).toPlainString() : percent;
    }

    private static String text(ChatEngine e, String agent) throws Exception {
        return UsageText.line(agent, e.usage().get(ChatStore.AGENTS.indexOf(agent)));
    }

    private static JsonNode web(ChatEngine e, String agent) throws Exception {
        for (JsonNode c : ChatServer.usage(e)) if (c.path("agent").asText().equals(agent)) return c.path("limits");
        throw new AssertionError();
    }

    private static JsonNode journal(ChatEngine e) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return JSON.readTree((String) s.rows("SELECT quota_json FROM chat_turn_metrics WHERE thread_id=? ORDER BY id LIMIT 1", e.threadId()).get(0).get("quota_json"));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "codex|-|-", "codex|null|null", "codex|\"mult\"|\"\"", "codex|true|{}", "codex|-5|-1", "claude|null|null", "claude|\"mult\"|\"\"", "claude|true|{}", "claude|-5|-1",
    })
    void whatIsNotGivenIsUnknownNotZero(String agent, String first, String second) throws Exception {
        ChatEngine e = turn(agent, first, second, "");
        assertFalse(text(e, agent).contains(" 0%"), text(e, agent));
        assertTrue(text(e, agent).contains("5 ore necunoscut") && text(e, agent).contains("săptămânal necunoscut"), text(e, agent));
        for (JsonNode w : web(e, agent)) assertTrue(w.has("percent") && w.get("percent").isNull(), w.toString());
        assertEquals(2, web(e, agent).size());
        assertTrue(journal(e).path("primary").path("usedPercent").isNull() && journal(e).path("secondary").path("usedPercent").isNull(), journal(e).toString());
        assertEquals(2, calls(agent).size(), "necunoscut nu e nici plin");
        assertFalse(last(e).text().contains("Cota planului"), last(e).text());
    }

    @ParameterizedTest
    @CsvSource({"claude", "codex"})
    void zeroSaidIsZero(String agent) throws Exception {
        ChatEngine e = turn(agent, "0", "0.0", "");
        assertTrue(text(e, agent).contains("5 ore 0%") && text(e, agent).contains("săptămânal 0%"), text(e, agent));
        for (JsonNode w : web(e, agent)) assertEquals(0, w.get("percent").asInt(-1));
        assertEquals(0, journal(e).path("primary").path("usedPercent").asDouble(-1));
        assertEquals(2, calls(agent).size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "codex|-|97|1", "codex|97|null|1", "codex|-|20|2", "claude|null|97|1", "claude|97|\"x\"|1", "claude|null|20|2",
        "codex|12|95|1", "codex|12|94.9|2", "codex|95.0|1|1", "claude|12|95|1", "claude|12|94.9|2", "claude|100|1|1", "codex|104|1|1",
    })
    void theKnownWindowStillStopsAtTheSameThreshold(String agent, String first, String second, int turns) throws Exception {
        ChatEngine e = turn(agent, first, second, "");
        assertEquals(turns, calls(agent).size());
        assertEquals(turns == 1, last(e).text().contains("Cota planului"), last(e).text());
        assertFalse(text(e, agent).contains(" 0%"), text(e, agent));
    }

    @Test
    void whatCodexReportsAfterTheTokensCounts() throws Exception {
        ChatEngine e = turn("codex", "12", "97", "late:");
        assertEquals(1, calls("codex").size());
        assertTrue(text(e, "codex").contains("săptămânal 97%"), text(e, "codex"));
    }

    @Test
    void aWindowOfUnknownLengthHasNoFalseName() {
        assertEquals("plan", UsageText.windowName(new ChatEngine.Window(3.0, 0, 0)));
        assertEquals("plan 3%", UsageText.window(new ChatEngine.Window(3.0, 0, 0)));
        assertNull(Agents.claudeLimits(null));
        assertNull(Agents.claudeLimits(JSON.createObjectNode().put("status", "allowed")), "fără cotă raportată nu se arată nimic");
        assertEquals("5 ore necunoscut", UsageText.window(Agents.claudeLimits(JSON.createObjectNode().put("rateLimitType", "five_hour").putNull("utilization")).primary()));
        assertEquals("săptămânal 97%", UsageText.window(Agents.claudeLimits(JSON.createObjectNode().put("rateLimitType", "seven_day").put("utilization", 0.97)).secondary()));
    }
}
