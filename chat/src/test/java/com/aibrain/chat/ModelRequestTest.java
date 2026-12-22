package com.aibrain.chat;

import com.aibrain.chat.ModelRequest.Action;
import com.aibrain.chat.ModelRequest.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What counts as an order about the model or the effort, for both providers, and what does not. */
class ModelRequestTest {

    private static final Router.Step SOL = new Router.Step("gpt-6.2-sol", "medium", false, false),
        OPUS = new Router.Step("opus", "medium", false, false);

    private static String said(String message, String agent) {
        ModelRequest r = ModelRequest.parse(message, agent);
        assertNull(r.problem(), message + " → " + r.problem());
        return r.action() == Action.SELECT ? r.model() + (r.effort() == null ? "" : " " + r.effort()) : r.action().name();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "continua cu sol high|gpt-6.2-sol high",
        "Continuă cu Sol High.|gpt-6.2-sol high",
        "continuă cu Sol|gpt-6.2-sol",
        "continuă cu sol|gpt-6.2-sol",
        "continuă cu modelul Sol High|gpt-6.2-sol high",
        "continuă cu modelul sol|gpt-6.2-sol",
        "treci la modelul sol|gpt-6.2-sol",
        "folosește GPT-6.2 Sol|gpt-6.2-sol",
        "folosește gpt-6.2-sol high|gpt-6.2-sol high",
        "FOLOSEȘTE GPT-6.2-SOL HIGH|gpt-6.2-sol high",
        "Folosește GPT-6.2 Sol cu reasoning High pentru întreaga remediere BUG-10 și BUG-11.|gpt-6.2-sol high",
        "continuă cu Astra|gpt-6.2-astra",
        "ok, continua cu astra xhigh|gpt-6.2-astra xhigh",
        "use Sol with high reasoning|gpt-6.2-sol high",
        "switch to GPT-6.2 Sol|gpt-6.2-sol",
        "please continue with Terra at medium effort|gpt-6.1-terra medium",
        "Sol High|gpt-6.2-sol high",
        "Sol Medium, te rog|gpt-6.2-sol medium",
        "GPT-6.2 Sol cu reasoning High|gpt-6.2-sol high",
        "nu cu astra, cu modelul sol|gpt-6.2-sol",
        "treci de la terra la sol high|gpt-6.2-sol high",
        "nu te opri și continuă cu sol high|gpt-6.2-sol high",
        "fă commit și continuă cu sol high|gpt-6.2-sol high",
        "Repară BUG-12 cu Sol High|gpt-6.2-sol high",
        "folosește `gpt-6.2-sol` high|gpt-6.2-sol high",
        "continuă cu luna|gpt-6-luna",
        "poți continua cu sol high?|gpt-6.2-sol high",
        "continuă cu sol, effort mare|gpt-6.2-sol high",
        "treci pe sol high, dar nu face push|gpt-6.2-sol high",
    })
    void codexModelsAreTakenAsTheUserSaysThem(String message, String expected) {
        assertEquals(expected, said(message, "codex"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "continuă cu opus high|opus high",
        "Continuă cu Opus High.|opus high",
        "folosește Haiku|haiku",
        "folosește haiku cu reasoning low|haiku low",
        "treci pe sonnet medium|sonnet medium",
        "use Sonnet with high reasoning|sonnet high",
        "switch to Fable|fable",
        "continuă cu Claude Fable max|fable max",
        "folosește claude-opus-5-5 high|claude-opus-5-5 high",
        "folosește Opus 5.5 high|claude-opus-5-5 high",
        "folosește opus|opus",
        "Opus High|opus high",
        "nu cu fable, cu opus|opus",
    })
    void claudeModelsToo(String message, String expected) {
        assertEquals(expected, said(message, "claude"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "continuă", "ok, continua", "continuă cu luna martie", "pe sol e umed", "nu cu astra", "ce e Astra?", "nu folosi sol high",
        "nu mai folosi astra", "don't use sol", "continuă fără astra", "de ce ai mers cu sol high?", "a mers cu sol high până acum",
        "Compară sol high cu terra medium", "care e mai bun, sol sau terra?", "mesajul „continua cu sol high” nu e recunoscut",
        "documentația spune: folosește gpt-6.2-sol high", "Exemplu: continuă cu Sol High.", "> continuă cu sol high",
        "router: gpt-6.2-sol high", "2026-12-21 18:00 continuă cu sol high", "```\ncontinuă cu sol high\n```", "`codex -m gpt-6.2-sol`",
        "plantele stau la sol", "solul e uscat", "solution high", "repară bugul din Solar.java", "am folosit astra ieri",
        "risc high, continuă", "Verificare high priority",
    })
    void whatIsNotAnOrderChangesNothing(String message) {
        ModelRequest r = ModelRequest.parse(message, "codex");
        assertFalse(r.any(), message + " → " + r);
        assertNull(r.problem(), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"nu cu opus", "de ce ai folosit haiku?", "documentația zice: treci pe fable", "opus a fost mai bun decât sonnet",
        "logul: continuă cu opus high", "nu trece pe sonnet"})
    void norForClaude(String message) {
        ModelRequest r = ModelRequest.parse(message, "claude");
        assertFalse(r.any(), message + " → " + r);
        assertNull(r.problem(), message);
    }

    @Test
    void whatIsUnclearIsSaidAndNotTaken() {
        for (String m : new String[]{"continuă cu sol și vezi umbrele", "folosește opus în meniul aplicației", "continuă cu astra sau cu terra",
                "pune reasoning high în config.toml"}) {
            ModelRequest r = ModelRequest.parse(m, m.contains("opus") ? "claude" : "codex");
            assertFalse(r.any(), m + " → " + r);
            assertNotNull(r.hint(), m);
        }
        // Inside a pasted document nothing is an order, but it is not passed over in silence.
        String document = "Vezi cerința de mai jos.\n" + "Text de umplutură despre proiect.\n".repeat(30) + "Continuă cu Sol High.\n" + "Alt text despre proiect.\n".repeat(30);
        ModelRequest r = ModelRequest.parse(document, "codex");
        assertFalse(r.any());
        assertNotNull(r.hint());
        assertEquals("gpt-6.2-sol high", said("Continuă cu Sol High.\n" + "Text despre proiect.\n".repeat(80), "codex"));
        assertEquals("gpt-6.2-sol high", said("Text despre proiect.\n".repeat(80) + "Folosește Sol High.", "codex"));
    }

    @Test
    void whatTheProviderDoesNotHaveIsRefusedWithTheReason() {
        assertTrue(ModelRequest.parse("folosește GPT-7 Sol", "codex").problem().contains("nu e în catalogul Codex"));
        assertTrue(ModelRequest.parse("continuă cu gpt-5.4-codex", "codex").problem().contains("gpt-6.2-sol"));
        assertTrue(ModelRequest.parse("continuă cu opus high", "codex").problem().contains("e model Claude"));
        assertTrue(ModelRequest.parse("continuă cu sol high", "claude").problem().contains("e model Codex"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ModelRequest.parse("continuă cu modelul luna ultra", "codex").on("codex", SOL))
            .getMessage().contains("nu are effort ultra"));
        assertThrows(IllegalArgumentException.class, () -> ModelRequest.parse("folosește opus ultra", "claude").on("claude", OPUS));
        assertThrows(IllegalArgumentException.class, () -> ModelRequest.parse("mărește reasoning effort", "claude")
            .on("claude", new Router.Step("opus", "max", false, false)));
    }

    @Test
    void eachAgentTakesItsOwnModelFromAMessageToBoth() {
        String m = "continuă cu opus high și cu sol medium";
        assertEquals("opus high", said(m, "claude"));
        assertEquals("gpt-6.2-sol medium", said(m, "codex"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "folosește reasoning high|high", "Reduce reasoning la medium|medium", "reasoning high|high", "setează effort xhigh|xhigh",
        "mărește raționamentul la maxim|max", "use low reasoning effort|low", "treci reasoning de la medium la high|high",
        "continuă cu efort mare|high", "keep the current model but increase reasoning effort|+1", "scade reasoning effort|-1",
    })
    void theEffortChangesAlone(String message, String expected) {
        for (String agent : ChatStore.AGENTS) {
            ModelRequest r = ModelRequest.parse(message, agent);
            assertEquals(Action.EFFORT, r.action(), message);
            assertEquals(expected, r.effort() != null ? r.effort() : r.shift() > 0 ? "+" + r.shift() : "" + r.shift(), message);
        }
    }

    @Test
    void theEffortIsCountedFromWhatRuns() {
        assertEquals("gpt-6.2-sol high", text(ModelRequest.parse("folosește reasoning high", "codex").on("codex", SOL)));
        assertEquals("gpt-6.2-sol high", text(ModelRequest.parse("mărește reasoning effort", "codex").on("codex", SOL)));
        assertEquals("opus low", text(ModelRequest.parse("scade reasoning effort", "claude").on("claude", OPUS)));
        assertEquals("gpt-6.2-astra medium", text(ModelRequest.parse("continuă cu astra", "codex").on("codex", SOL)), "efortul tău rămâne");
        // An own model outside the catalog: nothing is known about it, nothing is refused.
        assertEquals("alt-model high", text(ModelRequest.parse("folosește reasoning high", "codex").on("codex", new Router.Step("alt-model", "medium", false, false))));
    }

    private static String text(Router.Step s) {
        return s.model() + " " + s.effort();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "revino la modelul meu|CONFIGURED", "use my configured model|CONFIGURED", "folosește modelul configurat|CONFIGURED", "back to my own model, use it|CONFIGURED",
        "revino la selecția automată a modelului|AUTO", "treci pe rutare automată|AUTO", "back to automatic routing|AUTO", "alege tu modelul|AUTO",
        "lasă routerul să aleagă|AUTO", "continuă cu același model și reasoning|KEEP", "păstrează modelul curent|KEEP",
        "keep the same model|KEEP", "modelul meu de date e greșit|NONE", "repară modelul meu de date|NONE", "rulează testele automat|NONE",
        "nu reveni la modelul meu|NONE",
    })
    void theOtherOrders(String message, String expected) {
        for (String agent : ChatStore.AGENTS) assertEquals(Action.valueOf(expected), ModelRequest.parse(message, agent).action(), message);
    }

    @Test
    void theScopeIsTheWorkUnlessSaid() {
        assertEquals(Scope.ASSIGNMENT, ModelRequest.parse("continuă cu sol high", "codex").scope());
        assertEquals(Scope.TURN, ModelRequest.parse("folosește sol high doar pentru mesajul ăsta", "codex").scope());
        assertEquals(Scope.TURN, ModelRequest.parse("use opus just this time", "claude").scope());
        assertEquals(Scope.SESSION, ModelRequest.parse("folosește sol high pentru toată sesiunea", "codex").scope());
        assertEquals(Scope.SESSION, ModelRequest.parse("de acum încolo folosește opus high", "claude").scope());
    }

    @Test
    void whatIsLeftOfTheMessageSaysWhetherThereIsOtherWork() {
        assertFalse(ModelRequest.parse("Continuă cu Sol High.", "codex").rest().contains("sol"));
        assertTrue(ModelRequest.parse("folosește sol high și repară exportul", "codex").rest().contains("repara exportul"));
    }

    // ---- found by changing the code: each of these was decided by a line no test watched ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "codex|repară exportul cu GPT-6.2 Sol|gpt-6.2-sol",
        "codex|exportul, cu modelul astra|gpt-6.2-astra",
        "codex|lucrând la export, using GPT-6.2 Sol high|gpt-6.2-sol high",
        "codex|folosește modelul sol în continuare, reasoning high|gpt-6.2-sol high",
        "claude|repară exportul cu opus|opus",
        "claude|revino la modelul meu|CONFIGURED",
        "claude|înapoi la modelul meu|CONFIGURED",
        "codex|continuă cu același model|KEEP",
        "codex|reasoning high|EFFORT",
        "codex|modelul meu de date e greșit|NONE",
        "codex|modelul meu e lent la import|NONE",
        "codex|repară același model|NONE",
        "codex|reasoning-ul e prea lung în raport|NONE",
        "codex|ce reasoning high e ăsta?|NONE",
        "codex|nu reveni la selecția automată a modelului|NONE",
    })
    void theEdgesOfWhatIsAnOrder(String agent, String message, String expected) {
        assertEquals(expected, said(message, agent), message);
    }

    @Test
    void theEffortsAtTheEnds() {
        Router.Step top = new Router.Step("opus", "max", false, false), low = new Router.Step("opus", "low", false, false);
        ModelRequest up = ModelRequest.parse("mărește reasoning effort", "claude"), down = ModelRequest.parse("reduce reasoning effort", "claude");
        assertEquals(1, up.shift());
        assertEquals(-1, down.shift());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> up.on("claude", top)).getMessage().contains("mai mare"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> down.on("claude", low)).getMessage().contains("mai mic"));
        assertEquals("medium", up.on("claude", low).effort());
        assertEquals("low", down.on("claude", new Router.Step("opus", "medium", false, false)).effort());
        assertEquals("effort mai mare", up.said());
        assertEquals("effort mai mic", down.said());
        // A model AIBRAIN does not know goes to the CLI as it is; a full Claude id has its family's efforts.
        assertEquals("low", down.on("codex", new Router.Step("necunoscut", "medium", false, false)).effort());
        assertNull(ModelRequest.efforts("codex", "necunoscut"));
        assertEquals(ModelRequest.efforts("claude", "opus"), ModelRequest.efforts("claude", "claude-opus-5-5"));
        assertEquals(ModelRequest.efforts("claude", "opus"), ModelRequest.efforts("claude", "opus[1m]"));
        assertNull(ModelRequest.efforts("codex", "claude-opus-5-5"));
    }

    @Test
    void onlyTheOtherProvidersModelIsForeign() {
        assertTrue(ModelRequest.parse("continuă cu opus high", "codex").foreign());
        assertTrue(ModelRequest.parse("continuă cu sol high", "claude").problem().contains("model Codex, iar mesajul e pentru Claude"));
        assertFalse(ModelRequest.parse("folosește GPT-7 Sol", "codex").foreign());
        assertFalse(ModelRequest.parse("continuă", "codex").foreign());
    }

    @Test
    void aLongMessageIsReadAtItsEndsAlsoWithoutLines() {
        String filler = "text despre proiect ".repeat(80);
        assertEquals("gpt-6.2-sol high", said("Continuă cu Sol High. " + filler, "codex"));
        assertEquals("gpt-6.2-sol high", said(filler + ". Folosește Sol High.", "codex"));
        ModelRequest inside = ModelRequest.parse(filler + ". Folosește Sol High. " + filler, "codex");
        assertFalse(inside.any());
        assertNotNull(inside.hint());
        assertNull(ModelRequest.parse(filler, "codex").hint());
    }
}
