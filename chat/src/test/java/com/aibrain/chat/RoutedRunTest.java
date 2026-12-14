package com.aibrain.chat;

import com.aibrain.chat.RoutedRun.Attempt;
import com.aibrain.chat.RoutedRun.Report;
import com.aibrain.chat.RoutedRun.Status;
import com.aibrain.chat.Router.Decision;
import com.aibrain.chat.Router.Failure;
import com.aibrain.chat.Router.Kind;
import com.aibrain.chat.Router.Risk;
import com.aibrain.chat.Router.Step;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a routed run may reach and when it stops, with fake adapters: no CLI, no call. */
class RoutedRunTest {

    private static final ObjectMapper M = new ObjectMapper();

    /** Plays the given attempts in order (the last one repeats) and notes every launch. */
    private static final class Fake implements RoutedRun.Runner {
        final List<Step> launched = new ArrayList<>();
        final List<List<String>> restrictions = new ArrayList<>();
        private final List<Attempt> script;

        Fake(Attempt... script) {
            this.script = List.of(script);
        }

        @Override public Attempt run(String provider, Step step, List<String> flags) {
            launched.add(step);
            restrictions.add(flags);
            return script.get(Math.min(launched.size(), script.size()) - 1);
        }
    }

    private static final Attempt PASS = new Attempt(Set.of("devtrack"), List.of("Bash", "mcp__devtrack__get_item"), null, true);
    private static final Attempt FAIL = new Attempt(Set.of("devtrack"), List.of("Edit"), null, false);

    private static Decision standard(Router.Catalog c) {
        return Router.decide(new Router.Task(Kind.STANDARD, Risk.MEDIUM, false, true, false), c);
    }

    @Test
    void claudeSeesOnlyApprovedServersAndNoSubagents() throws Exception {
        List<String> flags = RoutedRun.claudeFlags(M.readTree(
            "{\"devtrack\":{\"command\":\"devtrack-mcp\"},\"virtual-lab\":{\"command\":\"x\"},\"genoffice\":{\"command\":\"y\"}}"));
        assertEquals("--strict-mcp-config", flags.get(0));
        var servers = M.readTree(flags.get(flags.indexOf("--mcp-config") + 1)).path("mcpServers");
        assertEquals(1, servers.size());
        assertTrue(servers.has("devtrack"));
        String denied = flags.get(flags.indexOf("--disallowedTools") + 1);
        for (String tool : new String[]{"Task", "Agent", "ScheduleWakeup", "CronCreate"}) assertTrue(denied.contains(tool), tool);
        // Missing or unknown configuration: no server at all, never more.
        assertEquals("{\"mcpServers\":{}}", RoutedRun.claudeFlags(null).get(2));
    }

    @Test
    void codexSwitchesOffPluginsSubagentsAndOtherServers() {
        List<String> flags = RoutedRun.codexFlags(Set.of("devtrack", "virtual_lab", "atlassian"));
        for (String f : new String[]{"plugins", "apps", "multi_agent", "multi_agent_v2"}) assertTrue(flags.contains(f), f);
        assertTrue(flags.contains("mcp_servers.virtual_lab.enabled=false"));
        assertTrue(flags.contains("mcp_servers.atlassian.enabled=false"));
        assertFalse(flags.contains("mcp_servers.devtrack.enabled=false"));
    }

    @Test
    void everyAttemptKeepsTheRestrictions() throws Exception {
        for (Router.Catalog c : new Router.Catalog[]{Router.claude(), Router.codex()}) {
            List<String> flags = List.of("--restrictie");
            Fake fake = new Fake(FAIL);
            Report r = RoutedRun.run(standard(c), flags, false, fake);
            assertEquals(Status.FAILED, r.status(), c.provider());
            assertTrue(fake.launched.size() > 1 && fake.launched.size() <= 6, fake.launched.toString());
            assertTrue(fake.restrictions.stream().allMatch(flags::equals));
            assertEquals(fake.launched, r.attempts());
        }
    }

    @Test
    void virtualLabStopsTheRunWithoutRetryOrEscalation() throws Exception {
        Attempt[] reaching = {
            new Attempt(Set.of("virtual-lab"), List.of(), null, true),
            new Attempt(Set.of(), List.of("mcp__virtual_lab__run_tests"), null, true),
            new Attempt(Set.of(), List.of("VirtualLab"), Failure.IMPLEMENTATION, false),
            new Attempt(Set.of(), List.of("mcp__genoffice__open"), null, true),
        };
        for (Attempt a : reaching) {
            for (Router.Catalog c : new Router.Catalog[]{Router.claude(), Router.codex()}) {
                Fake fake = new Fake(a);
                assertEquals(Status.BLOCKED, RoutedRun.run(standard(c), List.of(), false, fake).status(), a.toString());
                assertEquals(1, fake.launched.size());
            }
        }
    }

    @Test
    void missingEvidenceBlocksAndAnApprovedRunnerWorks() throws Exception {
        Report passed = RoutedRun.run(standard(Router.claude()), List.of(), false, new Fake(PASS));
        assertEquals(Status.VERIFIED, passed.status());
        assertEquals(1, passed.attempts().size());
        Fake noCheck = new Fake(new Attempt(Set.of(), List.of(), null, null));
        assertEquals(Status.BLOCKED, RoutedRun.run(standard(Router.codex()), List.of(), false, noCheck).status());
        assertEquals(1, noCheck.launched.size());
        Fake down = new Fake(new Attempt(Set.of(), List.of(), Failure.INFRASTRUCTURE, null));
        assertEquals(Status.FAILED, RoutedRun.run(standard(Router.codex()), List.of(), false, down).status());
        assertEquals(1, down.launched.size());
    }

    @Test
    void criticalRunsNeedApproval() throws Exception {
        Decision critical = Router.decide(new Router.Task(Kind.CRITICAL, Risk.HIGH, false, true, false), Router.claude());
        Fake unapproved = new Fake(PASS);
        assertEquals(Status.BLOCKED, RoutedRun.run(critical, List.of(), false, unapproved).status());
        assertTrue(unapproved.launched.isEmpty());
        assertEquals(Status.VERIFIED, RoutedRun.run(critical, List.of(), true, new Fake(PASS)).status());
        Decision manual = Router.decide(new Router.Task(Kind.STANDARD, Risk.LOW, false, false, false), Router.claude());
        assertEquals(Status.BLOCKED, RoutedRun.run(manual, List.of(), true, new Fake(PASS)).status());
    }
}
