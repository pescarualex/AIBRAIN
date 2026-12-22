package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The dedicated Virtual Lab server stays closed on every way a turn can start, as the CLI is really called; devtrack stays open. */
class RestrictionTest extends ChatEngineTestBase {

    enum P {
        CLAUDE("claude", "sonnet", "Opus", ".claude.json"), CODEX("codex", "terra", "Sol", ".codex/config.toml");

        final String agent, cheap, own, config;

        P(String agent, String cheap, String own, String config) {
            this.agent = agent;
            this.cheap = cheap;
            this.own = own;
            this.config = config;
        }
    }

    private static final String LEFT = "Încă nu.\\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"testele\"}", DONE = "Gata.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"}";
    private final long renewAt = RouterShadow.renewAt;

    @BeforeEach
    void servers() throws Exception {
        Path home = Path.of(env("HOME"));
        Files.createDirectories(home.resolve(".codex"));
        Files.writeString(home.resolve(".claude.json"), "{\"mcpServers\":{\"devtrack\":{},\"virtual-lab\":{}}}");
        Files.writeString(home.resolve(".codex/config.toml"), "[mcp_servers.devtrack]\ncommand = \"x\"\n[mcp_servers.virtual-lab]\ncommand = \"x\"\n");
    }

    @AfterEach
    void back() throws Exception {
        RouterShadow.renewAt = renewAt;
        for (P p : P.values()) Files.deleteIfExists(Path.of(env("HOME"), p.config));
    }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        return e;
    }

    private static void sql(String statement, Object... args) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            s.run(statement, args);
        }
    }

    private static void breakRoute(ChatEngine e) throws Exception {
        sql("UPDATE chat_route_sessions SET json='stricat' WHERE thread_id=?", e.threadId());
    }

    private static boolean closed(JsonNode call) {
        String argv = call.path("argv").toString();
        assertFalse(argv.contains("devtrack"), "devtrack nu e atins: " + argv);
        return argv.contains("virtual-lab");
    }

    private List<Boolean> closed(P p) throws Exception {
        return calls(p.agent).stream().map(RestrictionTest::closed).toList();
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aBrokenRouterDoesNotOpenIt(P p) throws Exception {
        ChatEngine e = adaptive("fallback-" + p.agent);
        send(e, "@" + p.agent + " repară exportul cu " + p.cheap + " high");
        breakRoute(e);
        Heard h = send(e, "@" + p.agent + " continuă");
        assertEquals(List.of(true, true), closed(p));
        assertTrue(h.reply(p.agent).note().contains("fără virtual-lab"), h.reply(p.agent).note());
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void norForWorkTheRouterHadPutOnItsOwnModel(P p) throws Exception {
        ChatEngine e = adaptive("routed-" + p.agent);
        send(e, "@" + p.agent + " repară exportul");
        breakRoute(e);
        send(e, "@" + p.agent + " continuă");
        assertEquals(List.of(true, true), closed(p), "nimeni nu a cerut modelul propriu: doar s-a stricat routerul");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void norWhenNothingIsKnownOfTheWork(P p) throws Exception {
        ChatEngine e = adaptive("unknown-" + p.agent);
        send(e, "@" + p.agent + " repară exportul cu " + p.cheap + " high");
        breakRoute(e);
        sql("UPDATE chat_assignments SET json='stricat' WHERE thread_id=?", e.threadId());
        send(e, "@" + p.agent + " continuă");
        assertTrue(closed(p).stream().allMatch(c -> c), closed(p).toString());
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void norInATurnThatStartsByItself(P p) throws Exception {
        ChatEngine e = adaptive("auto-" + p.agent);
        knob("MOCK_SAY_" + p.agent.toUpperCase(), LEFT + "||" + DONE);
        // The route breaks between the user's turn and the automatic one.
        ChatEngine.Route r = ChatEngine.parse("@" + p.agent + " repară exportul cu " + p.cheap + " high");
        e.send(r, new Heard() {
            @Override public void reply(ChatEngine.Entry x) {
                super.reply(x);
                if (x.author().equals(p.agent)) assertDone(() -> breakRoute(e));
            }
        });
        assertEquals(List.of(true, true), closed(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aTurnThatWouldStartByItselfWithoutItDoesNotStart(P p) throws Exception {
        ChatEngine e = adaptive("auto-config-" + p.agent);
        knob("MOCK_SAY_" + p.agent.toUpperCase(), LEFT + "||" + DONE);
        Path config = Path.of(env("HOME"), p.config);
        e.send(ChatEngine.parse("@" + p.agent + " repară exportul"), new Heard() {
            @Override public void reply(ChatEngine.Entry x) {
                super.reply(x);
                if (x.author().equals(p.agent)) assertDone(() -> {
                    Files.deleteIfExists(config);
                    Files.createDirectory(config);
                });
            }
        });
        assertEquals(List.of(true), closed(p));
        assertTrue(last(e).text().contains("nu pot opri Virtual Lab"), last(e).text());
    }

    private static void assertDone(ThrowingRunnable r) {
        try {
            r.run();
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void climbingByItselfDoesNotOpenItOnlyTheUserDoes(P p) throws Exception {
        ChatEngine e = adaptive("climb-" + p.agent);
        knob("MOCK_SAY_" + p.agent.toUpperCase(), "Implementarea rămâne incompletă.");
        send(e, "@" + p.agent + " repară exportul");
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            assertEquals(1, Assignment.current(s, e.threadId(), p.agent).escalations);
        }
        assertTrue(calls(p.agent).size() > 2);
        assertTrue(closed(p).stream().allMatch(c -> c), closed(p).toString());
        noKnobs();
        send(e, "@" + p.agent + " revino la modelul meu");
        List<Boolean> all = closed(p);
        assertFalse(all.get(all.size() - 1), "pe modelul cerut de utilizator ca al lui, accesul rămâne cel aprobat");
        breakRoute(e);
        send(e, "@" + p.agent + " continuă");
        all = closed(p);
        assertFalse(all.get(all.size() - 1), "și când routerul se strică");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aRenewedAndALostSessionKeepIt(P p) throws Exception {
        ChatEngine e = adaptive("renew-" + p.agent);
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[]}");
        send(e, "@" + p.agent + " repară exportul cu " + p.cheap + " high");
        RouterShadow.renewAt = 1000;
        send(e, "@" + p.agent + " continuă");
        RouterShadow.renewAt = renewAt;
        sql("UPDATE chat_agent_state SET session_id='00000000-0000-0000-0000-000000000000' WHERE thread_id=?", e.threadId());
        send(e, "@" + p.agent + " continuă");
        assertTrue(calls(p.agent).size() >= 4, "o încercare pe sesiunea pierdută și una nouă");
        assertTrue(closed(p).stream().allMatch(c -> c), closed(p).toString());
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void withTheListOfServersUnreadableNothingStartsWithoutIt(P p) throws Exception {
        ChatEngine e = adaptive("config-" + p.agent);
        send(e, "@" + p.agent + " repară exportul cu " + p.cheap + " high");
        Path config = Path.of(env("HOME"), p.config);
        Files.delete(config);
        Files.createDirectory(config);
        Heard h = send(e, "@" + p.agent + " continuă");
        breakRoute(e);
        Heard broken = send(e, "@" + p.agent + " continuă");
        assertEquals(1, calls(p.agent).size());
        for (Heard x : List.of(h, broken)) {
            assertFalse(x.reply(p.agent).ok());
            assertTrue(x.reply(p.agent).text().contains("Virtual Lab"), x.reply(p.agent).text());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "shadow", "adaptive"})
    void aModelAskedForByNameIsWithoutItInEveryMode(String mode) throws Exception {
        for (P p : P.values()) {
            ChatEngine e = open(project(mode + "-" + p.agent));
            e.command("/router " + mode);
            e.command("/check true");
            send(e, "@" + p.agent + " repară exportul cu " + p.cheap + " high");
            breakRoute(e);
            send(e, "@" + p.agent + " continuă");
            assertEquals(List.of(true, true), closed(p), mode);
        }
    }
}
