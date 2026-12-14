package com.aibrain.chat;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shadow mode through the engine: it records, and changes nothing about the turn. */
class ChatEngineRouterTest extends ChatEngineTestBase {

    @Test
    void offByDefaultRecordsNothing() throws Exception {
        ChatEngine e = open(project("router-off"));
        assertEquals("off", e.routerMode());
        send(e, "@both Ce face README?");
        assertTrue(e.shadowRoutes().isEmpty());
    }

    @Test
    void shadowRecordsWithoutExtraCallsOrModelFlags() throws Exception {
        Path p = project("router-shadow");
        ChatEngine e = open(p);
        e.setRouterMode("shadow");
        send(e, "@both Cum schimb parola?");
        var made = calls();
        assertEquals(2, made.size(), "un apel per agent, nimic în plus");
        for (var call : made)
            for (var arg : call.path("argv"))
                assertFalse(arg.asText().matches("--model|-m|--effort"), arg.asText());
        List<String> routes = e.shadowRoutes();
        assertEquals(2, routes.size());
        var claude = M.readTree(routes.get(0));
        assertEquals("claude", claude.path("provider").asText());
        assertEquals("CRITICAL", claude.path("kind").asText());
        assertEquals("opus", claude.path("chain").get(0).path("model").asText());
        assertEquals("gpt-6.2-astra", M.readTree(routes.get(1)).path("chain").get(0).path("model").asText());

        e.setRouterMode("off");
        send(e, "@claude încă un mesaj");
        assertEquals(2, e.shadowRoutes().size());
        assertThrows(IllegalArgumentException.class, () -> e.setRouterMode("adaptive"));
    }
}
