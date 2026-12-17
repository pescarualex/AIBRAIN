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
    void onByDefaultInEveryProjectUntilTheUserTurnsItOff() throws Exception {
        String was = RouterShadow.byDefault;
        RouterShadow.byDefault = "adaptive";   // the suite runs with it off
        try {
            Path p = project("router-default");
            ChatEngine e = open(p);
            assertEquals("adaptive", e.routerMode());
            assertEquals("Pornit implicit", e.routerState().title());
            assertTrue(e.routerState().on());
            assertTrue(e.command("/router").text().contains("adaptive (implicit)"));
            send(e, "@codex Ce face README?");
            assertEquals(1, e.shadowRoutes().size());
            try (ChatStore s = new ChatStore(com.aibrain.memory.ChatBridge.open())) {   // the journal, without turning anything on
                for (int i = 0; i < 100 && Journal.behind(s, e.threadId(), Integer.MAX_VALUE) > 0; i++) Thread.sleep(50);
                assertEquals(0, Journal.behind(s, e.threadId(), Integer.MAX_VALUE));
            }

            e.command("/router off");
            assertEquals("off", open(p).routerMode(), "rămâne oprit și după redeschidere");
            assertEquals("Oprit de tine în acest proiect", e.routerState().title());
            assertFalse(e.routerState().on());
            send(e, "@codex încă un mesaj");
            assertEquals(1, e.shadowRoutes().size());
            assertEquals("adaptive", open(project("router-other")).routerMode(), "doar în proiectul acela");

            e.command("/router adaptive");
            assertEquals("Pornit (ales de tine)", e.routerState().title());
            e.command("/router shadow");
            assertFalse(e.routerState().on());
        } finally {
            RouterShadow.byDefault = was;
        }
    }

    /** The journal writes from a connection of its own while messages are stored. */
    @Test
    void twoConnectionsCanWriteAtTheSameTime() throws Exception {
        long thread = open(project("two-writers")).threadId();
        var failed = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        List<Thread> all = new java.util.ArrayList<>();
        for (int n = 0; n < 4; n++) {
            Thread t = new Thread(() -> {
                try (ChatStore s = new ChatStore(com.aibrain.memory.ChatBridge.open())) {
                    for (int i = 0; i < 100; i++) s.append(thread, "system", "", null, "ok", "x", null);
                } catch (Throwable e) {
                    failed.set(e);
                }
            });
            all.add(t);
            t.start();
        }
        for (Thread t : all) t.join();
        assertEquals(null, failed.get());
    }

    @Test
    void offRecordsNothing() throws Exception {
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
        assertThrows(IllegalArgumentException.class, () -> e.setRouterMode("auto"));
    }
}
