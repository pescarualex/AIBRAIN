package com.aibrain.chat;

import com.aibrain.chat.TurnOutcome.State;
import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A long thread that went wrong, played again with the mock CLIs: the same order of messages, the same readings by the small model
 * and answers that end the same way. The texts are rewritten: nothing of the project is in them. The original models are what the session files recorded.
 */
class HistoryReplayTest extends ChatEngineTestBase {

    /** {@code was}: the model the turn ran on then (cheap or own); {@code now}: what it must run on now. "work" starts a piece of work. */
    private record Turn(int no, String message, String kind, String risk, String was, String now, State state, String answer) {}

    private static final String PLAN = "\n" + "1. Cerință: o etapă a lucrării, descrisă pe larg, cu verificările, dovezile și limitele ei, care se face în ordinea din plan și se raportează la urmă.\n".repeat(40);

    private static final List<Turn> HISTORY = List.of(
        new Turn(770, "Confirmă versiunea, actualizează metadatele și reia analiza TASK-10.", "STANDARD", "MEDIUM", "cheap medium", "cheap medium", State.UNKNOWN, "Versiunea e instalată, dar schema nu am confirmat-o direct."),
        new Turn(772, "Verificarea mediului ajunge. Reia TASK-10 și termină analiza.", "STANDARD", "MEDIUM", "cheap medium", "cheap medium", State.PARTIAL, "TASK-10 rămâne **incomplet**. Am rulat verificări locale."),
        new Turn(774, "# Analiză și stabilizare peste noapte\nReia TASK-10." + PLAN, "COMPLEX_DEBUG", "MEDIUM", "cheap medium", "own medium", State.UNKNOWN, "Am adăugat 50 de teste locale."),
        new Turn(776, "copiază raportul în docs", "SMALL_CHANGE", "LOW", "cheap medium", "own medium", State.UNKNOWN, "Am copiat raportul."),
        new Turn(778, "Oprește rapoartele. Următoarea etapă concretă este BUG-11: reprodu defectul.", "COMPLEX_DEBUG", "MEDIUM", "cheap medium", "own medium", State.UNKNOWN, "BUG-11 este reprodus."),
        new Turn(780, "Continuă remedierea BUG-11 și verifică în editor.", "COMPLEX_DEBUG", "HIGH", "cheap medium", "own medium", State.UNKNOWN, "Verificarea pentru BUG-11 trece."),
        new Turn(782, "finalizează investigațiile", "STANDARD", "MEDIUM", "cheap medium", "own medium", State.PARTIAL, "Investigația BUG-11 rămâne incompletă."),
        new Turn(784, "ok, continua", "STANDARD", "MEDIUM", "cheap medium", "own medium", State.UNKNOWN, "Am continuat remedierea."),
        new Turn(786, "continua investigatia", "STANDARD", "MEDIUM", "cheap medium", "own medium", State.UNKNOWN, "Am reprodus ambele cazuri rămase."),
        new Turn(788, "Investigația arată o slăbiciune comună. Înainte de alte corecții, cercetează evaluarea.", "COMPLEX_DEBUG", "MEDIUM", "cheap medium", "own medium", State.UNKNOWN, "Limitarea comună este confirmată."),
        new Turn(790, "Înregistrează constatarea și încheie o investigație mărginită.", "COMPLEX_DEBUG", "MEDIUM", "cheap medium", "own medium", State.UNKNOWN, "Am înregistrat constatarea."),
        new Turn(794, "# Implementarea planului aprobat, TASK-20–TASK-24" + PLAN, "STANDARD", "HIGH", "cheap medium", "own medium", State.PARTIAL, "Implementarea TASK-20–24 rămâne incompletă."),
        new Turn(796, "Planul e aprobat. Termină TASK-20, apoi imediat TASK-21 până la TASK-24.", "COMPLEX_DEBUG", "HIGH", "cheap medium", "own medium", State.UNKNOWN, "Am creat commitul pentru TASK-20."),
        new Turn(798, "Reia implementarea TASK-20–TASK-24 din stadiul curent; scopul e terminarea, nu un raport.", "STANDARD", "MEDIUM", "cheap medium", "own medium", State.PARTIAL, "**TASK-20–24 rămân incomplete.** Limita de execuție a întrerupt sesiunea."),
        new Turn(800, "continua cu {word} high", "STANDARD", "HIGH", "own medium", "own high", State.UNKNOWN, "Modelul activ este cel cerut."),
        new Turn(802, "ok, continua", "STANDARD", "MEDIUM", "own medium", "own high", State.COMPLETED, "Implementarea este comisă.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"checks\":\"pass\"}"),
        new Turn(806, "# Remedierea regresiilor BUG-30 și BUG-31" + PLAN, "STANDARD", "MEDIUM", "cheap medium", "own medium", State.PARTIAL, "**BUG-30 și BUG-31 nu sunt remediate.** Execuția a fost întreruptă de limita de execuție a turului."),
        new Turn(808, "continua", "STANDARD", "MEDIUM", "cheap medium", "own medium", State.PARTIAL, "Remedierea rămâne **nefinalizată**. Am verificat codul."),
        new Turn(810, "ok, continua", "STANDARD", "MEDIUM", "cheap medium", "own medium", State.PARTIAL, "Am adăugat o probă de regresie. Corecția rămâne nefinalizată."),
        new Turn(814, "Folosește modelul {word} cu reasoning High pentru întreaga remediere BUG-30 și BUG-31. Continuă de la testele de regresie.", "STANDARD", "MEDIUM", "own medium", "own high", State.PARTIAL, "Am implementat primele corecții. Remedierea rămâne incompletă."));

    private static String[] names(String agent) {
        return agent.equals("claude") ? new String[]{"sonnet", "opus", "opus"} : new String[]{"gpt-6.1-terra", "gpt-6.2-sol", "GPT-6.2 Sol"};
    }

    private static String told(String agent, JsonNode call) {
        List<String> a = new ArrayList<>();
        for (JsonNode x : call.path("argv")) a.add(x.asText());
        int i = a.indexOf(agent.equals("claude") ? "--model" : "-m");
        if (i < 0) return null;
        return a.get(i + 1) + " " + a.get(i + 3).replaceAll(".*=\"|\"$", "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theThreadStaysOnTheModelItNeeds(String agent) throws Exception {
        String[] n = names(agent);
        ChatEngine e = open(project("history-" + agent));
        e.command("/router adaptive");
        e.command("/router continuari=off");                        // turn by turn, to compare with what was
        e.command("/check true");
        StringBuilder out = new StringBuilder("turn\toriginal\tcorrected\tstate\tlimit claimed\n");
        String session = null;
        for (Turn t : HISTORY) {
            if (t.no == 814) e.newSessions();
            knob("MOCK_LOT", "{\"kind\":\"" + t.kind + "\",\"risk\":\"" + t.risk + "\",\"unfinished\":true,\"why\":\"lucrul\"}");
            knob("MOCK_SAY_" + agent.toUpperCase(), t.answer.replace("\n", "\\n"));
            String message = t.message.replace("{word}", n[2]);
            Heard h = send(e, "@" + agent + " " + message);
            var all = calls(agent);
            String told = told(agent, all.get(all.size() - 1));
            // Nothing told in a session: it goes on as it was, which is the user's own.
            session = told != null ? told : n[1] + " medium";
            String want = t.now.replace("cheap", n[0]).replace("own", n[1]);
            try (ChatStore s = new ChatStore(ChatBridge.open())) {
                Assignment a = Assignment.current(s, e.threadId(), agent);
                out.append(t.no).append('\t').append(t.was.replace("cheap", n[0]).replace("own", n[1])).append('\t').append(session).append('\t')
                    .append(a.outcome).append('\t').append(a.limitClaimed).append('\n');
                assertEquals(want, session, "#" + t.no + "\n" + out);
                assertEquals(t.state, a.outcome, "#" + t.no);
                assertEquals(t.no == 798 || t.no == 806, a.limitClaimed, "#" + t.no);
                var row = s.rows("SELECT model, effort, verified FROM chat_turn_metrics WHERE thread_id=? ORDER BY id DESC LIMIT 1", e.threadId()).get(0);
                assertFalse("MISMATCH".equals(row.get("verified")), "#" + t.no + " " + row);
                // Of a new session told nothing, the mock CLI does not say the effort: unknown, not a mismatch.
                assertTrue(row.get("effort") == null ? "UNVERIFIED".equals(row.get("verified")) : session.endsWith(String.valueOf(row.get("effort"))), "#" + t.no + " " + row);
            }
            assertTrue(h.reply(agent).ok());
        }
        Files.writeString(Path.of("target", "replay-" + agent + ".tsv"), out.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theUnfinishedRepairGoesOnWithoutTheUserAndStopsInTime(String agent) throws Exception {
        ChatEngine e = open(project("history-go-" + agent));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"lucrul\"}");
        List<String> answers = new ArrayList<>();
        for (Turn t : HISTORY) if (t.no >= 806 && t.no <= 810) answers.add(t.answer);
        answers.add("Corecțiile sunt gata.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"checks\":\"pass\"}");
        knob("MOCK_SAY_" + agent.toUpperCase(), String.join("||", answers));
        send(e, "@" + agent + " " + HISTORY.stream().filter(t -> t.no == 806).findFirst().get().message);
        // Then: three messages of the user and no repair. Now: one message.
        assertTrue(calls(agent).size() <= 4);
        assertEquals(1, e.last(50).stream().filter(ChatEngine.Entry::isUser).count());
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            Assignment a = Assignment.current(s, e.threadId(), agent);
            assertTrue(a.outcome == State.COMPLETED || e.last(50).get(e.last(50).size() - 1).text().contains("fără progres"), a.line() + e.last(3));
        }
    }
}
