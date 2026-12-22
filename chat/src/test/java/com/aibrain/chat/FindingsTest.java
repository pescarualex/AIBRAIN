package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-1434. What counts as looked at and got back, from the CLIs' own events. */
class FindingsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Set<String> claude(String... lines) throws Exception {
        Findings f = new Findings(Path.of("/p"));
        for (String l : lines) f.claude(JSON.readTree(l));
        return f.seen();
    }

    private static Set<String> codex(String... items) throws Exception {
        Findings f = new Findings(Path.of("/p"));
        for (String i : items) f.codex(JSON.readTree(i.startsWith("{\"type\"") ? i : "{\"type\":\"item.completed\",\"item\":" + i + "}"));
        return f.seen();
    }

    private static String call(String id, String name, String input) {
        return "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"input\":" + input + "}]}}";
    }

    private static String result(String id, String content) {
        return "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"" + id + "\",\"content\":" + content + "}]}}";
    }

    @Test
    void nothingReportedIsNotNothingDone() throws Exception {
        assertNull(claude());
        assertNull(claude("{\"type\":\"system\"}", "{\"type\":\"result\"}"));
        assertNull(codex("{\"type\":\"turn.completed\"}"));
        assertEquals(Set.of(), claude("{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"Gata\"}]}}"));
        assertEquals(Set.of(), codex("{\"id\":\"1\",\"type\":\"agent_message\",\"text\":\"Gata\"}"));
        JsonNode sub = JSON.readTree(call("a", "Read", "{\"file_path\":\"/p/x\"}").replace("{\"type\":\"assistant\"", "{\"type\":\"assistant\",\"parent_tool_use_id\":\"t\""));
        assertNull(claude(sub.toString()), "munca unui subagent e a lui");
    }

    @Test
    void changingAFileOrPlanningIsNotLooking() throws Exception {
        assertEquals(Set.of(), claude(call("a", "Edit", "{\"file_path\":\"/p/x\"}"), result("a", "\"ok\""), call("b", "Write", "{\"file_path\":\"/p/y\"}"), result("b", "\"ok\""),
            call("c", "TodoWrite", "{\"todos\":[{\"status\":\"pending\",\"content\":\"altceva\"}]}"), result("c", "\"ok\"")));
        assertEquals(Set.of(), codex("{\"id\":\"1\",\"type\":\"file_change\",\"changes\":[{\"path\":\"/p/x\",\"kind\":\"update\"}]}", "{\"id\":\"2\",\"type\":\"todo_list\",\"items\":[{\"text\":\"x\"}]}"));
    }

    @Test
    void aCommandIsTwoThingsItselfAndWhatItGave() throws Exception {
        Set<String> one = claude(call("a", "Bash", "{\"command\":\"mvn test 2>&1 | tail -5\"}"), result("a", "\"Failures: 2, Time: 1.5 s\""));
        assertEquals(2, one.size());
        assertTrue(one.contains("run:mvn test"), one.toString());
        assertEquals(one, claude(call("z", "Bash", "{\"command\":\"mvn  test\"}"), result("z", "[{\"type\":\"text\",\"text\":\"Failures: 2, Time: 12 s\"}]")), "durata nu e un rezultat");
        assertNotEquals(one, claude(call("a", "Bash", "{\"command\":\"mvn test\"}"), result("a", "\"Failures: 3, Time: 1.5 s\"")));
        assertEquals(Set.of("run:mvn test"), claude(call("a", "Bash", "{\"command\":\"mvn test\"}"), result("a", "\"\""), result("alt", "\"al altcuiva\"")));
    }

    @Test
    void codexSaysTheSameInItsOwnWay() throws Exception {
        String run = "{\"id\":\"1\",\"type\":\"command_execution\",\"command\":\"bash -lc 'mvn test'\",\"exit_code\":%d,\"aggregated_output\":\"%s\"}";
        Set<String> one = codex(run.formatted(1, "Failures: 2 in 3 s"));
        assertEquals(2, one.size());
        assertTrue(one.contains("run:mvn test"), one.toString());
        assertEquals(one, codex(run.formatted(1, "Failures: 2 in 9 s")));
        assertNotEquals(one, codex(run.formatted(0, "Failures: 2 in 3 s")), "codul de ieșire e și el un rezultat");
        assertEquals(Set.of("run:mvn test"), codex("{\"type\":\"item.started\",\"item\":" + run.formatted(1, "x") + "}"), "cât rulează nu are rezultat");
        String mcp = "{\"id\":\"2\",\"type\":\"mcp_tool_call\",\"server\":\"ci\",\"tool\":\"status\",\"arguments\":{\"run\":%d},\"result\":{\"state\":\"%s\"}}";
        assertNotEquals(codex(mcp.formatted(1, "ok")), codex(mcp.formatted(2, "ok")));
        assertNotEquals(codex(mcp.formatted(1, "ok")), codex(mcp.formatted(1, "failed")));
        assertTrue(codex("{\"id\":\"3\",\"type\":\"web_search\",\"query\":\"junit 5\"}").contains("web:junit 5"));
    }
}
