package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Telemetry and session routing through the engine, with the mock CLIs and a made-up DevTrack. */
class TelemetryTest extends ChatEngineTestBase {

    private static ChatStore store() throws Exception {
        return new ChatStore(ChatBridge.open());
    }

    private static List<Map<String, Object>> metrics(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = store()) {
            return s.rows("SELECT * FROM chat_turn_metrics WHERE project=? AND agent=? ORDER BY id", e.project(), agent);
        }
    }

    private static long num(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }

    private static String run(ChatEngine e, String command) throws Exception {
        return e.command(command).text();
    }

    private static JsonNode lastRoute(ChatEngine e) throws Exception {
        List<String> routes = e.shadowRoutes();
        return M.readTree(routes.get(routes.size() - 1));
    }

    private static String model(JsonNode route) {
        return route.path("chain").get(route.path("step").asInt()).path("model").asText();
    }

    @Test
    void claudeTokensAreCountedOnce() throws Exception {
        Telemetry.Tokens all = Telemetry.claude(M.readTree("""
            {"total_cost_usd":0.2,"usage":{"input_tokens":1,"output_tokens":2},"modelUsage":{
              "opus":{"inputTokens":10,"cacheReadInputTokens":100,"cacheCreationInputTokens":20,"outputTokens":50},
              "haiku":{"inputTokens":1,"cacheReadInputTokens":0,"cacheCreationInputTokens":0,"outputTokens":5}}}"""));
        assertArrayEquals(new Object[]{11L, 100L, 20L, 55L, "opus", 0.2, "measured:modelUsage"},
            new Object[]{all.uncached(), all.cacheRead(), all.cacheWrite(), all.output(), all.model(), all.apiCostEstimate(), all.source()});
        Telemetry.Tokens main = Telemetry.claude(M.readTree("""
            {"usage":{"input_tokens":1,"output_tokens":2},"modelUsage":{"opus":{"outputTokens":2}}}"""));
        assertEquals("measured:usage", main.source());
        assertNull(main.cacheRead());
        assertNull(main.apiCostEstimate());
        assertNull(Telemetry.claude(M.readTree("{}")).source());

        Telemetry.Tokens codex = Telemetry.codex("gpt", "medium", M.readTree(
            "{\"input_tokens\":100,\"cached_input_tokens\":70,\"cache_write_input_tokens\":10,\"output_tokens\":9,\"reasoning_output_tokens\":4}"));
        assertEquals(20L, codex.uncached());
        assertEquals(9L, codex.output());       // reasoning is inside it
        assertNull(Telemetry.codex("gpt", null, null).uncached());
    }

    /** Claude's figures for two real Haiku turns of one session (2026-12-14). */
    @Test
    void aResumedClaudeSessionReportsRunningTotals() throws Exception {
        String first = "{\"total_cost_usd\":0.0039138,\"usage\":{\"input_tokens\":2,\"cache_creation_input_tokens\":19558,"
            + "\"cache_read_input_tokens\":0,\"output_tokens\":4},\"modelUsage\":{\"haiku\":{\"inputTokens\":2,"
            + "\"cacheCreationInputTokens\":19558,\"cacheReadInputTokens\":0,\"outputTokens\":4}}}";
        String second = "{\"total_cost_usd\":0.00597613,\"usage\":{\"input_tokens\":2,\"cache_creation_input_tokens\":9799,"
            + "\"cache_read_input_tokens\":10033,\"output_tokens\":4},\"modelUsage\":{\"haiku\":{\"inputTokens\":4,"
            + "\"cacheCreationInputTokens\":29357,\"cacheReadInputTokens\":10033,\"outputTokens\":8}}}";
        ChatEngine e = open(project("totals"));
        try (ChatStore s = store()) {
            // Totals carried over the resume; then a session whose totals started again.
            for (String[] turns : new String[][]{{"carried", first, second}, {"reset", first, first}, {"lost", null, second}}) {
                String session = turns[0] + "-" + e.project();   // the test database outlives a run
                for (int i = 1; i <= 2; i++) {
                    if (turns[i] == null) continue;
                    long row = Telemetry.start(s, e.project(), 1, i, "claude", i == 1 ? null : session, null);
                    Telemetry.finish(s, row, "claude", new Agents.Result(true, session, "ok", null, false, null,
                        Telemetry.claude(M.readTree(turns[i]))), 1, false, i == 2, null, 0);
                }
            }
        }
        var rows = metrics(e, "claude");
        var carried = rows.get(1);
        assertEquals(2, num(carried, "input_uncached"));
        assertEquals(9799, num(carried, "cache_write"));
        assertEquals(10033, num(carried, "cache_read"));
        assertEquals(4, num(carried, "output"));
        assertEquals(0.00206233, (double) carried.get("api_cost_estimate"), 1e-9);
        assertEquals(19558, num(rows.get(3), "cache_write"));          // not carried: the turn's own
        var lost = rows.get(4);                                        // no earlier totals to subtract
        assertEquals(9799, num(lost, "cache_write"));
        assertEquals("measured:usage", lost.get("token_source"));
        assertNull(lost.get("api_cost_estimate"));
    }

    @Test
    void sessionCostFollowsClaudesRunningTotal() throws Exception {
        try (ChatStore s = store()) {
            String session = java.util.UUID.randomUUID().toString();
            double[][] turns = {{0.004, 0.004}, {0.006, 0.006}, {0.001, 0.007}, {0.003, 0.009}};   // the third starts again
            for (double[] t : turns) {
                s.saveUsage(888888, "claude", session, new ChatEngine.Usage("m", 1, 1, 1, 1, t[0], null, false));
                assertEquals(t[1], s.usage(888888, "claude").sessionCost(), 1e-9);
            }
        }
    }

    @Test
    void everyTurnIsMeasuredAndCodexIsPerTurn() throws Exception {
        ChatEngine e = open(project("measured"));
        send(e, "@both salut");
        send(e, "@both încă o dată");
        var claude = metrics(e, "claude");
        assertEquals(2, claude.size());
        assertEquals("ok", claude.get(0).get("outcome"));
        assertEquals("measured:usage", claude.get(0).get("token_source"));
        assertEquals(3, num(claude.get(0), "input_uncached"));
        assertEquals(40, num(claude.get(1), "output"));
        assertNull(claude.get(0).get("effort"));
        assertNull(claude.get(0).get("route_us"));      // router off: not measured, not zero
        assertNull(claude.get(0).get("task_key"));
        assertNotNull(claude.get(0).get("duration_ms"));
        var codex = metrics(e, "codex");
        assertEquals(30000, num(codex.get(0), "input_uncached"));
        assertEquals(30000, num(codex.get(1), "input_uncached"));   // the growth, not the session's 60000
        assertEquals(300, num(codex.get(1), "output"));
        assertNull(codex.get(1).get("cache_read"));
        assertEquals("gpt-mock", codex.get(1).get("model"));
    }

    @Test
    void aTaskOverItsBudgetStartsNoAgentUntilItIsRaised() throws Exception {
        ChatEngine e = open(project("budget"));
        assertTrue(run(e, "/task TASK-9 buget=1 risc=low ceva").contains("0 din 1 tokeni"));
        assertTrue(send(e, "@claude prima").reply("claude").ok());        // under the budget when sent
        int before = calls("claude").size();
        var blocked = send(e, "@claude a doua").reply("claude");
        assertFalse(blocked.ok());
        assertTrue(blocked.text().contains("bugetul task-ului TASK-9 e atins"), blocked.text());
        assertEquals(before, calls("claude").size());
        assertTrue(run(e, "/task").contains("risc LOW, buget:"));
        run(e, "/task TASK-9");                                             // selecting it again keeps the budget
        assertFalse(send(e, "@claude a treia").reply("claude").ok());
        run(e, "/task TASK-9 buget=2m");
        assertTrue(send(e, "@claude a patra").reply("claude").ok());
        run(e, "/task TASK-9 buget=off");
        assertTrue(run(e, "/task").contains("fără buget"));
    }

    @Test
    void failedAndCutShortTurnsAreUnknownNotZero() throws Exception {
        ChatEngine e = open(project("unknown"));
        run(e, "/task TASK-7");
        knob("MOCK_FAIL_CLAUDE", "1");
        send(e, "@claude încearcă");
        noKnobs();
        send(e, "@claude din nou");
        var rows = metrics(e, "claude");
        assertEquals("error", rows.get(0).get("outcome"));
        assertNull(rows.get(0).get("input_uncached"));
        run(e, "/accept");
        String report = run(e, "/kpi");
        assertTrue(report.contains("input nou indisponibil"), report);
        assertTrue(report.contains("2 tururi (1 eșuate sau întrerupte, 0 fără task)"), report);
        assertTrue(report.contains("Timp uman activ pe task acceptat: indisponibil"), report);
        assertTrue(report.contains("codex: niciun tur măsurat"), report);
        try (ChatStore s = store()) {
            Telemetry.start(s, e.project(), 999999, 1, "codex", null, null);
            var row = s.rows("SELECT * FROM chat_turn_metrics WHERE project=? AND agent='codex'", e.project()).get(0);
            assertEquals("running", row.get("outcome"));
            assertNull(row.get("output"));
        }
    }

    @Test
    void reportCountsATaskOnceAndKeepsProvidersApart() throws Exception {
        ChatEngine e = open(project("kpi"));
        run(e, "/task TASK-1");
        send(e, "@claude unu");
        send(e, "@codex doi");
        run(e, "/human 10 verificare");
        run(e, "/wait 30");
        run(e, "/accept");
        run(e, "/accept");
        run(e, "/reopen nu mergea");
        run(e, "/human 5");
        run(e, "/accept");
        String report = run(e, "/kpi 10");
        assertTrue(report.contains("Taskuri: 1 acceptate, 0 nerezolvate"), report);
        assertTrue(report.contains("Taskuri acceptate pe zi: 0.100"), report);
        assertTrue(report.contains("Timp uman activ pe task acceptat: 15 min"), report);
        assertTrue(report.contains("așteptare la aprobare: 30 min"), report);
        assertTrue(report.contains("input nou 3, cache scris 0"), report);
        assertTrue(report.contains("input nou 30000, cache scris indisponibil"), report);
        assertTrue(report.contains("reușite din prima: 0 din 1"), report);
        assertTrue(report.contains("defecte scăpate (urmărire 14 zile): indisponibil, 1 taskuri încă în urmărire"), report);

        // Accepted 20 days ago, with a defect found later: mature, and counted as escaped.
        try (ChatStore s = store()) {
            Instant old = Instant.now().minus(Duration.ofDays(20));
            Telemetry.event(s, e.project(), "TASK-1", "reject", null, null, null, old);
            Telemetry.event(s, e.project(), "TASK-1", "accept", null, null, null, old);
        }
        run(e, "/defect TASK-1 major pierde date");
        String later = run(e, "/kpi 30");
        assertTrue(later.contains("defecte scăpate (urmărire 14 zile): 100%, 0 taskuri încă în urmărire"), later);
    }

    @Test
    void aSessionKeepsItsRouteAndItsRisk() throws Exception {
        Path db = Path.of(env("HOME"), ".devtrack", "tracker.sqlite3");
        Files.createDirectories(db.getParent());
        Files.deleteIfExists(db);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items(id INTEGER PRIMARY KEY, kind TEXT, title TEXT, description TEXT, labels TEXT)");
            st.execute("CREATE TABLE requirements(id INTEGER PRIMARY KEY, code TEXT, title TEXT, acceptance_criteria TEXT)");
            st.execute("CREATE TABLE requirement_tasks(requirement_id INTEGER, task_id INTEGER)");
            st.execute("CREATE TABLE requirement_bugs(requirement_id INTEGER, bug_id INTEGER)");
            st.execute("INSERT INTO items VALUES(5,'task','Buton de export','Adaugă un buton','[]')");
            st.execute("INSERT INTO items VALUES(6,'task','Export','Adaugă exportul','[]')");
            st.execute("INSERT INTO requirements VALUES(1,'REQ-001','Export cu autentificare','cere parola')");
            st.execute("INSERT INTO requirement_tasks VALUES(1,6)");
        }
        ChatEngine e = open(project("sessions"));
        run(e, "/router shadow");
        run(e, "/task TASK-5");
        send(e, "@claude începe");
        assertEquals("sonnet", model(lastRoute(e)));
        assertEquals("inițializare", lastRoute(e).path("transition").asText());
        send(e, "@claude ce face README?");          // alone it would be the cheap route
        assertEquals("sonnet", model(lastRoute(e)));
        assertTrue(lastRoute(e).path("transition").isNull());

        send(e, "@claude schimbă și parola");
        assertEquals("opus", model(lastRoute(e)));
        assertTrue(lastRoute(e).path("transition").asText().contains("prompt cache"));
        send(e, "@claude da");
        assertEquals("HIGH", lastRoute(e).path("risk").asText());
        e.newSessions();
        send(e, "@claude continuă");
        assertEquals("opus", model(lastRoute(e)));

        // The requirement's text raises the risk of the next task from its start.
        run(e, "/task TASK-6");
        send(e, "@claude da");
        assertEquals("opus", model(lastRoute(e)));
        for (JsonNode call : calls())
            for (JsonNode arg : call.path("argv")) assertFalse(arg.asText().matches("--model|--effort"), arg.asText());
        assertNotNull(metrics(e, "claude").get(0).get("route_us"));
    }

    @Test
    void aFailedCheckIsAVerifiedFailure() throws Exception {
        ChatEngine e = open(project("gate"));
        run(e, "/router shadow");
        run(e, "/check false");
        knob("MOCK_EDIT_CLAUDE", "src/nou.txt");
        send(e, "@claude adaugă o linie");
        e.awaitChecks();
        var row = metrics(e, "claude").get(0);
        assertEquals("fail", row.get("gate"));
        assertEquals(1, num(row, "files_changed"));
        JsonNode route = lastRoute(e);
        assertEquals(1, route.path("step").asInt());
        assertTrue(route.path("transition").asText().startsWith("verificare picată"), route.toString());
    }
}
