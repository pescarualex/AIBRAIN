package com.aibrain.chat;

import com.aibrain.chat.Router.Action;
import com.aibrain.chat.Router.Catalog;
import com.aibrain.chat.Router.Decision;
import com.aibrain.chat.Router.Failure;
import com.aibrain.chat.Router.Kind;
import com.aibrain.chat.Router.Risk;
import com.aibrain.chat.Router.Step;
import com.aibrain.chat.Router.Task;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The routing rules and KPIs: offline, with simulated catalogs and outcomes. */
class RouterTest {

    static Task task(Kind kind, Risk risk) {
        return new Task(kind, risk, true, true, false);
    }

    static String start(Decision d) {
        return d.start() == null ? d.action().name() : d.start().model() + " " + d.start().effort();
    }

    @Test
    void cheapRoutesOnlyForLowRisk() {
        assertEquals("haiku medium", start(Router.decide(task(Kind.SMALL_CHANGE, Risk.LOW), Router.claude())));
        assertEquals("gpt-6-luna medium", start(Router.decide(task(Kind.SMALL_CHANGE, Risk.LOW), Router.codex())));
        for (Risk r : new Risk[]{Risk.UNKNOWN, Risk.MEDIUM}) {
            assertEquals("sonnet medium", start(Router.decide(task(Kind.SMALL_CHANGE, r), Router.claude())));
            assertEquals("gpt-6.1-terra medium", start(Router.decide(task(Kind.EXPLORE, r), Router.codex())));
        }
        Task untested = new Task(Kind.SMALL_CHANGE, Risk.LOW, false, true, false);
        assertEquals("sonnet medium", start(Router.decide(untested, Router.claude())));
    }

    @Test
    void highRiskOverridesKindAndNeedsApproval() {
        for (Kind k : Kind.values()) {
            Decision d = Router.decide(task(k, Risk.HIGH), Router.claude());
            assertEquals("opus high", start(d), k.name());
            assertTrue(d.needsApproval(), k.name());
            assertTrue(d.chain().stream().noneMatch(s -> s.model().equals("haiku") || s.model().equals("sonnet")), k.name());
        }
        Step last = Router.decide(task(Kind.CRITICAL, Risk.HIGH), Router.claude()).chain().get(1);
        assertEquals("fable", last.model());
        assertTrue(last.needsApproval());
    }

    @Test
    void deterministicAndUnclearTasksUseNoModel() {
        Decision d = Router.decide(new Task(Kind.STANDARD, Risk.LOW, true, true, true), Router.codex());
        assertEquals(Action.DETERMINISTIC, d.action());
        assertTrue(d.chain().isEmpty());
        assertEquals(Action.CLARIFY, Router.decide(new Task(Kind.STANDARD, Risk.LOW, true, false, false), Router.claude()).action());
    }

    @Test
    void unsupportedRoutesAreExplicitAndNeverUpgraded() {
        // Offline local model: the planned fallback, and it says so.
        Decision summary = Router.decide(task(Kind.SUMMARY, Risk.LOW), Router.claude());
        assertEquals("haiku low", start(summary));
        assertEquals(List.of("qwen2.5-coder:14b: fără rulare locală"), summary.excluded());
        Catalog local = new Catalog("claude", Router.claude().models(), "qwen2.5-coder:14b");
        assertTrue(Router.decide(task(Kind.SUMMARY, Risk.LOW), local).start().local());
        // The cheap start is missing: no silent move to the dearer model.
        Catalog noHaiku = new Catalog("claude", Map.of("sonnet", Set.of("medium"), "opus", Set.of("medium")), null);
        Decision d = Router.decide(task(Kind.EXPLORE, Risk.LOW), noHaiku);
        assertEquals(Action.KEEP_MANUAL, d.action());
        assertNull(d.start());
        // An unsupported effort further down only leaves the chain.
        Decision std = Router.decide(task(Kind.STANDARD, Risk.MEDIUM), noHaiku);
        assertEquals(List.of("sonnet", "opus"), std.chain().stream().map(Step::model).toList());
        assertEquals(1, std.excluded().size());
    }

    @Test
    void providerNeverChanges() {
        for (Kind k : Kind.values()) {
            for (Risk r : Risk.values()) {
                assertTrue(Router.decide(task(k, r), Router.claude()).chain().stream()
                    .noneMatch(s -> s.model().startsWith("gpt")), k + " " + r);
                assertTrue(Router.decide(task(k, r), Router.codex()).chain().stream()
                    .allMatch(s -> s.local() || s.model().startsWith("gpt-")), k + " " + r);
            }
        }
    }

    @Test
    void escalationIsBounded() {
        Decision d = Router.decide(task(Kind.STANDARD, Risk.MEDIUM), Router.claude());
        for (Failure f : new Failure[]{Failure.INFRASTRUCTURE, Failure.MISSING_CONTEXT, Failure.FLAKY_TEST})
            assertTrue(Router.next(d, 0, 0, 0, f, true).stop(), f.name());
        assertEquals(0, Router.next(d, 0, 0, 0, Failure.IMPLEMENTATION, true).step());
        assertEquals(1, Router.next(d, 0, 1, 0, Failure.IMPLEMENTATION, true).step());
        assertEquals(1, Router.next(d, 0, 0, 0, Failure.IMPLEMENTATION, false).step());
        assertEquals(2, Router.next(d, 1, 1, 1, Failure.IMPLEMENTATION, true).step());
        assertTrue(Router.next(d, 1, 1, 2, Failure.IMPLEMENTATION, true).stop());
        assertTrue(Router.next(d, 2, 1, 2, Failure.IMPLEMENTATION, true).stop());
        Decision critical = Router.decide(task(Kind.CRITICAL, Risk.HIGH), Router.claude());
        assertTrue(Router.next(critical, 0, 1, 0, Failure.IMPLEMENTATION, true).reason().contains("aprobare"));
    }

    @Test
    void virtualLabIsOffEverywhere() {
        assertFalse(Router.VIRTUAL_LAB_ENABLED);
        for (String tool : new String[]{"mcp__virtual-lab__run", "VirtualLab", "virtual_lab.start", "mcp__Virtual_Lab__x", null})
            assertFalse(Router.toolAllowed(tool), String.valueOf(tool));
        assertTrue(Router.toolAllowed("mcp__devtrack__get_item"));
        for (Kind k : Kind.values()) {
            for (Catalog c : new Catalog[]{Router.claude(), Router.codex()})
                assertTrue(Router.decide(task(k, Risk.LOW), c).chain().stream().allMatch(s -> Router.toolAllowed(s.model())));
        }
    }

    @Test
    void messagesAreReadConservatively() {
        String[][] cases = {
            {"Ce face funcția parse?", "EXPLORE", "LOW"},
            {"Rezumă fișierul README", "SUMMARY", "LOW"},
            {"De ce nu merge butonul?", "STANDARD", "UNKNOWN"},
            {"Adaugă un buton de export", "STANDARD", "UNKNOWN"},
            {"da, fă-o", "STANDARD", "UNKNOWN"},
            {"Cum schimb parola?", "CRITICAL", "HIGH"},
            {"Repară migrarea bazei de date", "CRITICAL", "HIGH"},
            {"Investighează blocajul intermitent", "COMPLEX_DEBUG", "MEDIUM"},
            {"Propune o arhitectură pentru cache", "ARCHITECTURE", "MEDIUM"},
            {"Fă un review pe diff", "REVIEW", "MEDIUM"},
            {"Scrie teste pentru Router", "TEST_GEN", "MEDIUM"},
        };
        for (String[] c : cases) {
            Task t = Router.classify(c[0], false);
            assertEquals(c[1] + " " + c[2], t.kind() + " " + t.risk(), c[0]);
        }
        assertEquals(Kind.ARCHITECTURE, Router.classify("Ce facem cu exportul?", true).kind());
    }

    @Test
    void theRouterOnlyGoesBelowTheUsersOwnModel() {
        Step sol = new Step("gpt-6.2-sol", "medium", false, false), terra = new Step("gpt-6.1-terra", "medium", false, false);
        for (Kind k : Kind.values())
            for (Risk r : Risk.values()) {
                Router.Lot lot = new Router.Lot(k, r, null, null, true, false);
                Router.Session s = Router.session(null, null, lot, true, false, Router.codex()).session();
                Step step = Router.applicable(s, Router.codex(), sol, true);
                if (step != null) {
                    assertTrue(Router.rank(step) < Router.rank(sol), k + " " + r);
                    assertTrue(r == Risk.LOW || r == Risk.MEDIUM, k + " " + r);
                }
                // On Terra already, or on a model we do not know: nothing is cheaper for work.
                if (k == Kind.STANDARD) assertNull(Router.applicable(s, Router.codex(), terra, true));
                assertNull(Router.applicable(s, Router.codex(), new Step("alt-model", "medium", false, false), true));
            }
    }

    @Test
    void aModelCountsOnlyWhenItIsNamedForTheWork() {
        assertEquals("gpt-6.2-astra", ModelRequest.parse("continuă cu Astra", "codex").model());
        assertEquals("gpt-6.2-sol", ModelRequest.parse("treci la modelul sol", "codex").model());
        assertEquals("opus", ModelRequest.parse("folosește opus", "claude").model());
        for (String no : new String[]{"continuă cu luna martie", "pe sol e umed", "nu cu astra", "ce e Astra?", "continuă"})
            assertNull(ModelRequest.parse(no, "codex").model(), no);
        assertNull(ModelRequest.parse("cu astra", "claude").model(), "alt furnizor");
    }

    @Test
    void theVerdictComesFromHowTheUserWrites() {
        for (String good : new String[]{"super! continua", "ok, perfect. Continua", "nice job! mai sapa", "super treaba!"})
            assertEquals(true, Router.verdict(good), good);
        for (String bad : new String[]{"nu merge internetul", "a picat si de data asta actions", "super, dar tot nu apare",
                "ceva nu e in regula"})
            assertEquals(false, Router.verdict(bad), bad);
        for (String none : new String[]{"continua", "fa commit", "ce mai ramane?"}) assertNull(Router.verdict(none), none);
    }

    // ---- KPIs ----

    static RouterKpi.Entry entry(String task, String provider, boolean accepted, Double usage, Double human,
                                 boolean mature, boolean defect) {
        return new RouterKpi.Entry(task, provider, accepted, usage, human, 30, mature, defect);
    }

    @Test
    void kpisCountFailuresReopeningsAndUnknowns() {
        List<RouterKpi.Entry> entries = List.of(
            entry("a", "claude", false, 10.0, 2.0, false, false),     // failed attempt: its cost counts
            entry("a", "claude", true, 20.0, 3.0, true, true),
            entry("b", "claude", true, 10.0, 1.0, false, false),      // follow-up pending
            entry("c", "claude", true, 10.0, 1.0, true, false),
            entry("c", "claude", false, 5.0, 1.0, false, false),      // reopened: not accepted any more
            entry("d", "codex", true, 1000.0, 99.0, true, true));     // the other provider's ledger
        RouterKpi.Kpi k = RouterKpi.compute("claude", entries, 2);
        assertEquals(2, k.accepted());
        assertEquals(1, k.unresolved());
        assertEquals(1, k.followUpPending());
        assertEquals(27.5, k.usagePerAccepted());
        assertEquals(4.0, k.humanMinutesPerAccepted());
        assertEquals(1.0, k.acceptedPerDay());
        assertEquals(1.0, k.escapeRate());
        assertEquals(150.0, k.approvalWaitMinutes());

        RouterKpi.Kpi unknown = RouterKpi.compute("claude",
            List.of(entry("a", "claude", true, null, null, false, false)), 1);
        assertNull(unknown.usagePerAccepted());
        assertNull(unknown.humanMinutesPerAccepted());
        assertNull(unknown.escapeRate());
        RouterKpi.Kpi none = RouterKpi.compute("claude", List.of(entry("a", "claude", false, 3.0, 1.0, false, false)), 1);
        assertNull(none.usagePerAccepted());
    }

    @Test
    void strongerRouteWinsWhenItCostsLessToAcceptance() {
        Decision d = Router.decide(task(Kind.STANDARD, Risk.MEDIUM), Router.claude());
        Step sonnet = d.chain().get(0), opus = d.chain().get(2);
        RouterKpi.Evidence baseline = new RouterKpi.Evidence(opus, 8, 10, 10, 10, 0.8, 0);
        RouterKpi.Evidence cheap = new RouterKpi.Evidence(sonnet, 8, 9, 30, 15, 0.8, 0);
        RouterKpi.Evidence strong = new RouterKpi.Evidence(opus, 8, 10, 10, 10, 0.8, 0);
        assertEquals(opus, RouterKpi.select(d, List.of(cheap, strong), baseline).orElseThrow());
        // Too few samples, worse quality or no baseline: the rules stay.
        assertTrue(RouterKpi.select(d, List.of(new RouterKpi.Evidence(sonnet, 4, 1, 1, 1, 1, 0)), baseline).isEmpty());
        assertTrue(RouterKpi.select(d, List.of(new RouterKpi.Evidence(sonnet, 8, 1, 1, 1, 0.7, 0)), baseline).isEmpty());
        assertTrue(RouterKpi.select(d, List.of(new RouterKpi.Evidence(sonnet, 8, 1, 1, 1, 0.9, 0.1)), baseline).isEmpty());
        assertTrue(RouterKpi.select(d, List.of(strong), null).isEmpty());
        // A critical task's chain has no cheap model to pick.
        Decision critical = Router.decide(task(Kind.CRITICAL, Risk.HIGH), Router.claude());
        assertTrue(RouterKpi.select(critical, List.of(new RouterKpi.Evidence(sonnet, 8, 1, 1, 1, 1, 0)), baseline).isEmpty());
    }
}
