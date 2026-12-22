package com.aibrain.chat;

import com.aibrain.chat.Assignment.Relation;
import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The work a message belongs to, and how it is kept. */
class AssignmentTest extends ChatEngineTestBase {

    static Assignment work(String agent, long thread) {
        Assignment a = new Assignment();
        a.project = "p";
        a.thread = thread;
        a.agent = agent;
        a.seq = 1;
        a.objective = "repară BUG-10 și BUG-11";
        return a;
    }

    @ParameterizedTest
    @ValueSource(strings = {"continuă", "ok, continua", "Super! Continuă.", "da", "mergi mai departe", "hai continua", "continue", "ok, go ahead", "keep going please",
        "continuă de unde ai rămas", "reia lucrarea", "da-i drumul", "scuze, continuă", "continue with the work", "termină lucrarea"})
    void goingOnIsReadFromTheWords(String m) {
        assertEquals(Relation.CONTINUE, Assignment.relation(m, m, work("codex", 1), null), m);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"ce mai e de făcut?|STATUS", "status?|STATUS", "unde ai rămas|STATUS", "what's left?|STATUS", "nu merge butonul|RECOVERY",
        "continuă cu exportul|", "repară și filtrele|", "ok, dar schimbă culoarea|", "fă commit|"})
    void otherMessagesAreAQuestionACorrectionOrNotKnown(String m, String expected) {
        assertEquals(expected == null ? null : Relation.valueOf(expected), Assignment.relation(m, m, work("codex", 1), null), m);
    }

    @Test
    void anotherTaskIsAnotherWorkAndAnEndedOneOnlyGoesOnWhenAsked() {
        Assignment a = work("codex", 1);
        assertEquals(Relation.NEW, Assignment.relation("orice", "orice", null, null));
        a.task = "TASK-1";
        assertEquals(Relation.NEW, Assignment.relation("continuă", "continuă", a, "TASK-2"));
        assertEquals(Relation.CONTINUE, Assignment.relation("continuă", "continuă", a, "TASK-1"));
        assertEquals(Relation.CONTINUE, Assignment.guess("mai repară și BUG-11", a));
        assertEquals(Relation.CONTINUE, Assignment.guess("schimbă și culoarea", a), "nesigur: rămâne lucrarea");
        assertEquals(Relation.NEW, Assignment.guess("repară BUG-99", a));
        a.status = Assignment.COMPLETED;
        assertEquals(Relation.NEW, Assignment.guess("schimbă și culoarea", a));
        assertEquals(Relation.CONTINUE, Assignment.relation("continuă", "continuă", a, "TASK-1"));
        assertNull(Assignment.relation("nu merge butonul", "nu merge butonul", a, null));
    }

    @Test
    void itemsAndSizeAreCounted() {
        assertEquals(Set.of("BUG-10", "BUG-11", "BUG-12", "TASK-7"), Assignment.items("BUG-10–BUG-12 și TASK-007"));
        assertEquals(3, Assignment.items("bug-10 până la 12").size());
        assertEquals(Set.of("BUG-10", "BUG-900"), Assignment.items("BUG-10 – BUG-900"));
        assertEquals(Set.of("BUG-10"), Assignment.items("BUG-10-2"));
        assertTrue(Assignment.large("remediază BUG-10–BUG-12"));
        assertFalse(Assignment.large("remediază BUG-10 și BUG-11"));
        assertFalse(Assignment.large("1. a\n2. b\n3. c\n4. d\n5. e"), "o listă scurtă nu e o lucrare mare");
        assertTrue(Assignment.large("Cerințe\n" + "1. o etapă de lucru descrisă pe larg, cu tot ce trebuie făcut, verificat, documentat și raportat apoi în tracker, inclusiv testele, dovezile și limitele cunoscute la final.\n".repeat(7)));
    }

    @Test
    void whatGoesOnIsNeverJudgedEasier() {
        assertEquals(Router.Kind.CRITICAL, Assignment.harder(Router.Kind.CRITICAL, Router.Kind.STANDARD));
        assertEquals(Router.Kind.ARCHITECTURE, Assignment.harder(Router.Kind.STANDARD, Router.Kind.ARCHITECTURE));
        assertEquals(Router.Kind.REVIEW, Assignment.harder(Router.Kind.STANDARD, Router.Kind.REVIEW));
        assertEquals(Router.Risk.HIGH, Assignment.riskier(Router.Risk.HIGH, Router.Risk.LOW));
        assertEquals(Router.Risk.MEDIUM, Assignment.riskier(Router.Risk.LOW, Router.Risk.MEDIUM));
        assertEquals(Router.Risk.HIGH, Assignment.riskier(Router.Risk.HIGH, Router.Risk.UNKNOWN));
        assertEquals(Router.Risk.LOW, Assignment.riskier(Router.Risk.UNKNOWN, Router.Risk.LOW));
    }

    @Test
    void eachAgentHasItsOwnAndItOutlivesTheProcess() throws Exception {
        long t = System.nanoTime();
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            Assignment claude = work("claude", t), codex = work("codex", t);
            claude.prefer(new Router.Step("opus", "high", false, false), false, ModelRequest.Scope.ASSIGNMENT);
            claude.save(s);
            codex.save(s);
            assertNotEquals(claude.id, codex.id);
        }
        try (ChatStore s = new ChatStore(ChatBridge.open())) {     // as after a restart
            Assignment claude = Assignment.current(s, t, "claude"), codex = Assignment.current(s, t, "codex");
            assertEquals("opus high", claude.preference().model() + " " + claude.preference().effort());
            assertNull(codex.preference());
            assertNull(Assignment.current(s, t + 1, "claude"), "alt fir");
            Assignment.end(s, t, "codex", Assignment.CANCELLED);
            assertTrue(Assignment.current(s, t, "claude").open());
            assertFalse(Assignment.current(s, t, "codex").open());
            // A turn that ends after the Stop does not open the work again.
            codex.saveUnlessStopped(s);
            assertFalse(Assignment.current(s, t, "codex").open());
            Assignment next = work("claude", t);
            next.save(s);
            assertEquals(Assignment.REPLACED, Assignment.load(s, claude.id).status);
            Assignment.end(s, t, null, Assignment.RESET);
            assertNull(Assignment.current(s, t, "claude"));
            assertNull(Assignment.current(s, t, "codex"));
        }
    }

    @Test
    void aRowOfAnotherVersionIsStillRead() throws Exception {
        long t = System.nanoTime();
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            s.run("INSERT INTO chat_assignments(project,thread_id,agent,seq,status,json,created_at,updated_at) VALUES('p',?,'codex',1,'active',?,'','')",
                t, "{\"objective\":\"x\",\"unCampViitor\":3}");
            assertEquals("x", Assignment.current(s, t, "codex").objective);
        }
    }

    @Test
    void anOlderDatabaseGetsTheNewTableAndColumnsAndKeepsItsRows() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tmp.resolve("v13.db")); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)");
            for (String sql : ChatStore.SCHEMA) if (!sql.contains("chat_assignments")) st.execute(sql);
            st.execute("INSERT INTO chat_turn_metrics(project,thread_id,seq,agent,started_at,outcome,model) VALUES('p',1,1,'codex','2026-12-01T00:00:00Z','ok','gpt-6.2-sol')");
            for (int i = 0; i < 2; i++) {
                ChatStore s = new ChatStore(c);
                assertNull(Assignment.current(s, 1, "codex"));
                var row = s.rows("SELECT model, launched, verified, assignment FROM chat_turn_metrics").get(0);
                assertEquals("gpt-6.2-sol", row.get("model"));
                assertNull(row.get("verified"), "nemăsurat atunci: rămâne necunoscut");
            }
        }
    }

    @Test
    void theSizesAtTheEdge() {
        String five = "1. a\n2. b\n3. c\n4. d\n5. e\n", four = "1. a\n2. b\n3. c\n4. d\n";
        assertTrue(Assignment.large(five + "x".repeat(1201 - five.length())));
        assertFalse(Assignment.large(five + "x".repeat(1200 - five.length())));
        assertFalse(Assignment.large(four + "x".repeat(1300)));
        assertEquals(51, Assignment.items("BUG-10–60").size());
        assertEquals(1, Assignment.items("BUG-10–61").size());
    }

    @Test
    void aQuestionOnlyLooksAndALongMessageIsNotAWordToGoOn() {
        Assignment a = work("codex", 1);
        Relation look = Assignment.relation("unde e fișierul de configurare?", "unde e fișierul de configurare?", a, null);
        assertTrue(look != null && !look.goesOn() && look != Relation.NEW, "" + look);
        assertNull(Assignment.relation("poți repara și exportul?", "poți repara și exportul?", a, null));
        String longer = "continuă " + "te rog ".repeat(40);
        assertNull(Assignment.relation(longer, longer, a, null));
        assertTrue(Relation.CONTINUE.goesOn() && Relation.RECOVERY.goesOn());
        for (Relation r : new Relation[]{Relation.NEW, Relation.SUBTASK, Relation.STATUS, Relation.CLARIFY}) assertFalse(r.goesOn(), r.name());
        a.objective = null;
        assertEquals(Relation.CONTINUE, Assignment.guess("repară BUG-99", a), "nu se știe la ce se lucra");
    }
}
