package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.aibrain.chat.ModelRequest.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the user orders about the model, through the engine: one of two, back to their own, and when the routing state is broken. */
class OrderTest extends ChatEngineTestBase {

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        return e;
    }

    private static Assignment work(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return Assignment.current(s, e.threadId(), agent);
        }
    }

    private static String launched(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return String.valueOf(s.rows("SELECT launched FROM chat_turn_metrics WHERE thread_id=? AND agent=? ORDER BY id DESC LIMIT 1", e.threadId(), agent).get(0).get("launched"));
        }
    }

    private static String observed(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            var r = s.rows("SELECT model, effort FROM chat_turn_metrics WHERE thread_id=? AND agent=? ORDER BY id DESC LIMIT 1", e.threadId(), agent).get(0);
            return r.get("model") + " " + r.get("effort");
        }
    }

    private static final String CHEAP_CLAUDE = "sonnet high", CHEAP_CODEX = "terra high";

    private static String cheap(String agent) { return agent.equals("claude") ? CHEAP_CLAUDE : CHEAP_CODEX; }

    private static String own(String agent) { return agent.equals("claude") ? "opus medium" : "gpt-6.2-sol medium"; }

    // ---- BUG-1436: one model or another ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Use Sonnet or Opus", "codex|Use Terra or Astra", "claude|Folosește Sonnet sau Opus.", "codex|Folosește Terra ori Astra.", "claude|Use either Sonnet or Opus for this.",
        "codex|Folosește fie Terra, fie Astra.", "claude|Use Sonnet high or Opus medium.", "claude|Use Sonnet/Opus.", "codex|Continue with Terra / Astra", "claude|Choose between Sonnet and Opus.",
        "claude|Fix the export with Sonnet or Opus.", "claude|Repară exportul cu Sonnet sau cu Opus.", "claude|Use Sonnet, or Opus if it fails.", "codex|Use Terra, or maybe Astra.", "claude|Use Sonnet or Terra.",
        "claude|Use Opus or claude-sonnet-5-6.", "claude|Continuă cu Sonnet, sau poate Opus.", "claude|Use Haiku, Sonnet or Opus.",
    })
    void betweenTwoNothingIsChosenAndTheUserIsTold(String agent, String text) {
        ModelRequest r = ModelRequest.parse(text, agent);
        assertFalse(r.any(), text + " → " + r);
        assertNull(r.problem(), text);
        assertNotNull(r.hint(), text);
        assertTrue(r.hint().contains("nu am ales"), r.hint());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Use Sonnet high or medium.", "codex|Folosește Terra high sau medium.", "claude|Use high or medium reasoning.", "codex|Folosește reasoning high sau medium.",
    })
    void norBetweenTwoEfforts(String agent, String text) {
        ModelRequest r = ModelRequest.parse(text, agent);
        assertFalse(r.any(), text + " → " + r);
        assertNotNull(r.hint(), text);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Should I use Sonnet or Opus?", "claude|Don't use Sonnet or Haiku.", "claude|Nu folosi Sonnet sau Haiku.", "codex|\"Use Terra or Astra\" is what the docs say.", "claude|The docs say: use Sonnet or Opus.",
        "claude|Am comparat Sonnet sau Opus în raport.", "codex|Terra or Astra would both do.", "claude|`Use Sonnet or Opus`",
    })
    void talkOfTwoModelsIsNoOrder(String agent, String text) {
        ModelRequest r = ModelRequest.parse(text, agent);
        assertFalse(r.any(), text + " → " + r);
        assertNull(r.problem(), text);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Use Opus, not Sonnet or Haiku.|opus", "claude|Use Opus instead of Sonnet or Haiku.|opus", "claude|Use Opus. The parser or the export may be wrong.|opus", "codex|Use Astra and fix A or B.|gpt-6.2-astra",
        "claude|Use Sonnet or the fix will be too slow.|sonnet", "claude|Use Opus high for the parser or the export.|opus",
    })
    void oneNamedClearlyStaysChosen(String agent, String text, String model) {
        ModelRequest r = ModelRequest.parse(text, agent);
        assertEquals(Action.SELECT, r.action(), text);
        assertEquals(model.replace("gpt-6.2-astra", r.model().endsWith("-astra") ? r.model() : "astra"), r.model());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void anAmbiguousOrderLeavesTheChosenModelAndSaysSo(String agent) throws Exception {
        ChatEngine e = adaptive("ambiguous-" + agent);
        send(e, "@" + agent + " repară exportul cu " + cheap(agent));
        String before = launched(e, agent);
        String either = "@" + agent + (agent.equals("claude") ? " continue with Haiku or Opus" : " continue with Luna or Astra");
        Heard h = send(e, either);
        assertEquals(before, launched(e, agent));
        assertTrue(h.reply(agent).note().contains("nu am ales niciunul"), h.reply(agent).note());
        ChatEngine off = open(project("ambiguous-off-" + agent));
        off.command("/router off");
        h = send(off, either);
        assertTrue(String.valueOf(h.reply(agent).note()).contains("nu am ales niciunul"), "și cu routerul oprit: " + h.reply(agent).note());
        assertFalse(calls(agent).get(calls(agent).size() - 1).path("argv").toString().matches(".*(?:haiku|luna|astra).*"));
    }

    // ---- BUG-1437: back to what the user configured ----

    @ParameterizedTest
    @ValueSource(strings = {
        "Use my configured model.", "Return to my configured default model.", "Continue using my default model.", "use the configured model for this check", "Go back to the model I configured.",
        "Use the default model again.", "Use the model from my settings.", "Use my own settings for the rest of this work.", "Switch back to my usual model.", "Restore my default model and effort.",
        "Stop using Sonnet, use my configured model.", "Use my normal model to finish this.", "Continue with the model set in my config.", "Go back to the original model.", "Please use my model for this.",
        "Revino la modelul meu.", "Folosește configurația mea implicită.", "Folosește modelul configurat pentru verificarea asta.", "Folosește modelul meu implicit de acum.", "Revino la setările mele.",
        "Continuă cu modelul meu obișnuit.", "Folosește modelul din configurație.", "Folosește modelul pe care l-am configurat.", "Nu mai folosi Sonnet, revino la modelul meu.", "Restaurează modelul meu implicit.",
        "Treci înapoi pe modelul din setările mele.", "Folosește modelul meu, nu Sonnet.", "Lucrează cu modelul meu de data asta.",
    })
    void theirOwnModelIsUnderstoodInOtherWordsToo(String text) {
        for (String agent : ChatStore.AGENTS) {
            ModelRequest r = ModelRequest.parse(text, agent);
            assertEquals(Action.CONFIGURED, r.action(), text + " → " + r);
            assertNull(r.effort(), text);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Use my model for users in the export.", "Folosește modelul meu de date în export.", "Use the default model for the Order class.", "Add a default model to the settings page.", "Why do you use my default model?",
        "Don't use my default model.", "Nu folosi modelul meu.", "Use the configured model class in Parser.", "The docs say: use the default model.", "\"Use my configured model\" is the button's text.",
        "Restore the default configuration file.", "Use the default settings page as an example.", "Folosește configurația implicită a serverului.", "Reset the default settings in the app.", "Use my settings class.",
        "Use the default configuration for nginx.", "Setează modelul implicit în meniu.", "Use the default configuration.", "Reset the default settings.",
    })
    void theProjectsOwnModelsAreNot(String text) {
        ModelRequest r = ModelRequest.parse(text, "claude");
        assertFalse(r.any(), text + " → " + r);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|use the configured model for this check", "codex|use the configured model for this check", "claude|Folosește modelul din configurație.", "codex|Continue with the model I configured.",
    })
    void theChoiceIsClearedAndTheConfiguredModelAndEffortComeBack(String agent, String text) throws Exception {
        ChatEngine e = adaptive("own-" + agent + Math.abs(text.hashCode()));
        send(e, "@" + agent + " repară exportul cu " + cheap(agent));
        assertFalse(launched(e, agent).equals(own(agent)));
        Heard h = send(e, "@" + agent + " " + text);
        assertEquals(own(agent), launched(e, agent));
        assertTrue(h.reply(agent).note().contains("modelul tău, cerut de tine"), h.reply(agent).note());
        assertNull(work(e, agent).preference());
        String argv = calls(agent).get(calls(agent).size() - 1).path("argv").toString();
        assertTrue(argv.contains(agent.equals("claude") ? "opus" : "gpt-6.2-sol") && argv.contains("medium"), "numite, și într-o sesiune reluată: " + argv);
        send(e, "@" + agent + " continuă");
        // Already there, so nothing is passed; what it ran on is what counts.
        assertTrue(launched(e, agent).isEmpty() || launched(e, agent).equals(own(agent)), launched(e, agent));
        assertTrue(Execution.same(own(agent).split(" ")[0], observed(e, agent).split(" ")[0]) && observed(e, agent).endsWith(" medium"), "reluarea nu păstrează alegerea veche: " + observed(e, agent));
        assertTrue(e.command("/router status").text().contains("configurația ta") || e.command("/router status").text().contains("modelul tău"), e.command("/router status").text());
    }
}
