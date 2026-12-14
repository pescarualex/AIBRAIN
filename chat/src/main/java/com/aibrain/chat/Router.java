package com.aibrain.chat;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The adaptive model router's policy: pure rules, no calls, no I/O. It picks a model and effort
 * inside the provider the user chose; it never moves a task to the other provider.
 *
 * <p>The routes are starting hypotheses (AIBRAIN-unified-adaptive-model-router-v4.md §3, §12.2),
 * not measured optima. Model ids checked on 2026-12-14 against Claude Code 2.1.346 and the model
 * catalog of codex-cli 0.174.0; the plan's "GPT-6.3 Astra" is not in it, so Astra is gpt-6.2-astra.
 */
final class Router {

    static final String POLICY = "poc1-2026-12-14";

    enum Kind { SUMMARY, EXPLORE, SMALL_CHANGE, STANDARD, COMPLEX_DEBUG, ARCHITECTURE, TEST_GEN, REVIEW, CRITICAL }

    /** UNKNOWN is not LOW: only LOW opens the cheap routes. */
    enum Risk { LOW, MEDIUM, HIGH, UNKNOWN }

    record Task(Kind kind, Risk risk, boolean explicitTests, boolean clearCriteria, boolean deterministic) {}

    record Step(String model, String effort, boolean local, boolean needsApproval) {}

    /** What a provider offers: model id to supported efforts; {@code localModel} null = no local runner. */
    record Catalog(String provider, Map<String, Set<String>> models, String localModel) {
        boolean supports(Step s) {
            if (s.local()) return localModel != null;
            Set<String> efforts = models.get(s.model());
            return efforts != null && efforts.contains(s.effort());
        }
    }

    enum Action {
        /** Existing code does it: no model call. */
        DETERMINISTIC,
        /** Run on {@code chain.get(0)}; the rest is the escalation order. */
        ROUTE,
        /** Acceptance criteria are unclear: ask, do not implement on a guess. */
        CLARIFY,
        /** No validated route: the user's own model stays. */
        KEEP_MANUAL
    }

    record Decision(String provider, String policy, Kind kind, Risk risk, Action action, List<Step> chain,
                    List<String> excluded, String reason, boolean needsApproval) {
        Step start() { return chain.isEmpty() ? null : chain.get(0); }
    }

    // ---- catalogs ----

    private static final Set<String> CLAUDE_EFFORTS = Set.of("low", "medium", "high", "xhigh", "max");
    private static final Set<String> CODEX_EFFORTS = Set.of("low", "medium", "high", "xhigh", "max", "ultra");

    static Catalog claude() {
        return new Catalog("claude", Map.of("haiku", CLAUDE_EFFORTS, "sonnet", CLAUDE_EFFORTS,
            "opus", CLAUDE_EFFORTS, "fable", CLAUDE_EFFORTS), null);
    }

    static Catalog codex() {
        return new Catalog("codex", Map.of("gpt-6-luna", Set.of("low", "medium", "high", "xhigh", "max"),
            "gpt-6.1-terra", CODEX_EFFORTS, "gpt-6.2-sol", CODEX_EFFORTS, "gpt-6.2-astra", CODEX_EFFORTS), null);
    }

    static Catalog catalog(String provider) {
        return switch (provider) {
            case "claude" -> claude();
            case "codex" -> codex();
            default -> throw new IllegalArgumentException("provider necunoscut: " + provider);
        };
    }

    // ---- routes ----

    private static Step s(String model, String effort) { return new Step(model, effort, false, false); }

    private static final Step LOCAL = new Step("qwen2.5-coder:14b", "", true, false);

    private static List<Step> chain(String provider, Kind kind) {
        if (provider.equals("claude")) {
            return switch (kind) {
                case SUMMARY -> List.of(LOCAL, s("haiku", "low"), s("sonnet", "medium"));
                case EXPLORE -> List.of(s("haiku", "low"), s("sonnet", "medium"));
                case SMALL_CHANGE -> List.of(s("haiku", "medium"), s("sonnet", "medium"));
                case STANDARD -> List.of(s("sonnet", "medium"), s("sonnet", "high"), s("opus", "medium"));
                case TEST_GEN, REVIEW -> List.of(s("sonnet", "medium"), s("opus", "medium"));
                case COMPLEX_DEBUG, ARCHITECTURE -> List.of(s("opus", "medium"), s("opus", "high"));
                case CRITICAL -> List.of(s("opus", "high"), new Step("fable", "high", false, true));
            };
        }
        return switch (kind) {
            // Not Luna for reading: it answered without opening files (BUG-469); Terra low read them 24 of 24 times.
            case SUMMARY -> List.of(LOCAL, s("gpt-6.1-terra", "low"), s("gpt-6.1-terra", "medium"));
            case EXPLORE -> List.of(s("gpt-6.1-terra", "low"), s("gpt-6.1-terra", "medium"));
            case SMALL_CHANGE -> List.of(s("gpt-6-luna", "medium"), s("gpt-6.1-terra", "medium"));
            case STANDARD, TEST_GEN, REVIEW -> List.of(s("gpt-6.1-terra", "medium"), s("gpt-6.2-sol", "medium"));
            case COMPLEX_DEBUG -> List.of(s("gpt-6.2-sol", "medium"), s("gpt-6.2-astra", "medium"));
            case ARCHITECTURE -> List.of(s("gpt-6.2-astra", "medium"), s("gpt-6.2-astra", "high"));
            case CRITICAL -> List.of(s("gpt-6.2-astra", "high"), s("gpt-6.2-astra", "xhigh"));
        };
    }

    static Decision decide(Task task, Catalog catalog) {
        String provider = catalog.provider();
        boolean critical = task.risk() == Risk.HIGH || task.kind() == Kind.CRITICAL;
        if (task.deterministic())
            return new Decision(provider, POLICY, task.kind(), task.risk(), Action.DETERMINISTIC, List.of(), List.of(),
                "există cod care face asta: fără apel de model", critical);
        boolean changes = task.kind() == Kind.SMALL_CHANGE || task.kind() == Kind.STANDARD || task.kind() == Kind.CRITICAL;
        if (changes && !task.clearCriteria())
            return new Decision(provider, POLICY, task.kind(), task.risk(), Action.CLARIFY, List.of(), List.of(),
                "criterii de acceptare neclare", critical);

        Kind kind = task.kind();
        String reason = "tip " + kind;
        if (critical) {
            kind = Kind.CRITICAL;
            reason = "risc mare: rută puternică, review independent și aprobare";
        } else if (task.risk() != Risk.LOW
                && (kind == Kind.SUMMARY || kind == Kind.EXPLORE || kind == Kind.SMALL_CHANGE)) {
            kind = Kind.STANDARD;
            reason = "risc " + task.risk() + ": fără rută ieftină";
        } else if (kind == Kind.SMALL_CHANGE && !task.explicitTests()) {
            kind = Kind.STANDARD;
            reason = "schimbare mică fără teste explicite: rută standard";
        }

        List<Step> usable = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (Step step : chain(provider, kind)) {
            if (catalog.supports(step)) {
                usable.add(step);
                continue;
            }
            excluded.add(step.model() + (step.effort().isEmpty() ? "" : "/" + step.effort())
                + (step.local() ? ": fără rulare locală" : ": model sau effort nedisponibil"));
            // A missing local model has a planned fallback; a missing cloud start must not become a dearer one.
            if (usable.isEmpty() && !step.local())
                return new Decision(provider, POLICY, task.kind(), task.risk(), Action.KEEP_MANUAL, List.of(), excluded,
                    "ruta de pornire nu e disponibilă: rămâne modelul ales manual", critical);
        }
        if (usable.isEmpty())
            return new Decision(provider, POLICY, task.kind(), task.risk(), Action.KEEP_MANUAL, List.of(), excluded,
                "nicio rută disponibilă", critical);
        return new Decision(provider, POLICY, task.kind(), task.risk(), Action.ROUTE, List.copyOf(usable), excluded,
            reason, critical || usable.get(0).needsApproval());
    }

    // ---- after a failed attempt ----

    enum Failure { IMPLEMENTATION, INFRASTRUCTURE, MISSING_CONTEXT, FLAKY_TEST }

    static final int MAX_SAME_MODEL_RETRIES = 1, MAX_ESCALATIONS = 2;

    /** {@code step}: index in the chain to run next, or -1 to stop and report. */
    record Next(int step, String reason) {
        boolean stop() { return step < 0; }
    }

    /**
     * What follows a failed attempt on {@code chain.get(step)}. Only an implementation failure spends
     * another attempt; nothing is repeated silently. An escalation to a step that needs approval is
     * returned as such: the caller asks before running it.
     */
    static Next next(Decision d, int step, int retriesHere, int escalations, Failure failure, boolean retryHasEvidence) {
        if (failure != Failure.IMPLEMENTATION)
            return new Next(-1, "eșec " + failure + ": nu justifică alt model; se raportează");
        if (retryHasEvidence && retriesHere < MAX_SAME_MODEL_RETRIES)
            return new Next(step, "o reîncercare pe același model");
        if (escalations < MAX_ESCALATIONS && step + 1 < d.chain().size())
            return new Next(step + 1, d.chain().get(step + 1).needsApproval() ? "escaladare: cere aprobare" : "escaladare");
        return new Next(-1, "limita de încercări atinsă: task nerezolvat");
    }

    // ---- one route per session ----

    /** The route a CLI session keeps: the task it was chosen for, the chain step, the changes made to it. */
    record Session(String task, Decision decision, int step, int escalations, int riskRaises, boolean adaptive, int ran) {
        Session(String task, Decision decision, int step, int escalations, int riskRaises) {
            this(task, decision, step, escalations, riskRaises, false, 0);
        }

        /** {@code on}: this turn runs on the router's model, at {@code step}. */
        Session running(boolean on) {
            return new Session(task, decision, step, escalations, riskRaises, on, on ? step : ran);
        }
    }

    private static boolean readOnly(Kind kind) {
        return kind == Kind.SUMMARY || kind == Kind.EXPLORE;
    }

    /**
     * The step adaptive execution may run for this session, or null: low risk only, no approval
     * needed, and work that can change files only when the project has a check.
     */
    static Step applicable(Session s, Catalog catalog, boolean hasCheck) {
        Decision d = s.decision();
        if (d.action() != Action.ROUTE || d.risk() != Risk.LOW || d.needsApproval()) return null;
        if (!readOnly(d.kind()) && !hasCheck) return null;
        int i = s.step();
        while (i > 0 && d.chain().get(i).needsApproval()) i--;
        Step step = d.chain().get(i);
        return step.needsApproval() || step.local() || !catalog.supports(step) ? null : step;
    }

    /** {@code transition}: why the route differs from before (null = unchanged). */
    record Turn(Session session, String transition) {}

    static final String CACHE_NOTE = " (schimbarea modelului ar reconstrui prompt cache-ul)";

    private static final Pattern CONTINUATION = Pattern.compile(
        "^(da|ok|okay|yes|continua|continue|fa-o|fa o|fa asta|fa$|mergi|go|proceed|aplica|implementeaza-o|sigur|perfect)\\b.*");

    static boolean isContinuation(String message) {
        String t = plain(message);
        return t.length() < 60 && CONTINUATION.matcher(t).matches();
    }

    private static String label(Session s) {
        if (s.decision().chain().isEmpty()) return s.decision().action().name();
        Step step = s.decision().chain().get(s.step());
        return step.model() + " " + step.effort();
    }

    /**
     * The route for a turn. It is chosen when the session starts (or the task changes) from the task's
     * text and the explicit risk, and kept: a continuation inherits it. A running session changes only
     * when a message shows high risk, once; it never gets cheaper. {@code fresh}: no CLI session yet.
     */
    static Turn session(Session prev, String task, String taskText, Risk taskRisk, String message, boolean plan,
                        boolean fresh, Catalog catalog) {
        Task said = classify(message, plan);
        Risk now = taskRisk == Risk.HIGH ? Risk.HIGH : said.risk();   // the user's declared risk counts at once
        boolean same = prev != null && java.util.Objects.equals(prev.task(), task);
        if (same && (!fresh || isContinuation(message))) {
            // A read-only route does not carry over to work, nor to a "da" that may confirm a proposal.
            // Only a message that itself reads as a question stays on it: an unknown verb is not one.
            if (readOnly(prev.decision().kind()) && now != Risk.HIGH && !readOnly(said.kind())) {
                Decision d = decide(new Task(Kind.STANDARD, Risk.UNKNOWN, false, true, false), catalog);
                Session work = new Session(task, d, 0, prev.escalations(), prev.riskRaises(), prev.adaptive(), 0);
                return new Turn(work, "cerere de lucru pe o rută de citire: " + label(prev) + " → " + label(work) + CACHE_NOTE);
            }
            // A low risk the user declared and then changed or took back no longer holds.
            if (now != Risk.HIGH && prev.decision().risk() == Risk.LOW
                    && (taskRisk == Risk.MEDIUM || (!readOnly(prev.decision().kind()) && taskRisk != Risk.LOW))) {
                Decision d = decide(new Task(Kind.STANDARD, taskRisk == null ? Risk.UNKNOWN : taskRisk, false, true, false), catalog);
                Session plain = new Session(task, d, 0, prev.escalations(), prev.riskRaises(), prev.adaptive(), 0);
                return new Turn(plain, "riscul task-ului s-a schimbat: " + label(prev) + " → " + label(plain) + CACHE_NOTE);
            }
            if (now != Risk.HIGH || prev.decision().risk() == Risk.HIGH || prev.riskRaises() > 0)
                return new Turn(prev, null);
            Decision d = decide(new Task(Kind.CRITICAL, Risk.HIGH, false, true, false), catalog);
            Session raised = new Session(task, d, 0, prev.escalations(), prev.riskRaises() + 1, prev.adaptive(), 0);
            return new Turn(raised, "risc ridicat într-un mesaj: " + label(prev) + " → " + label(raised) + CACHE_NOTE);
        }
        Task base = taskText == null ? said : classify(taskText, plan);
        Risk risk = taskRisk != null ? taskRisk : base.risk();
        if (base.risk() == Risk.HIGH || now == Risk.HIGH
                || (same && task != null && prev.decision().risk() == Risk.HIGH)) risk = Risk.HIGH;
        Kind kind = risk == Risk.HIGH ? Kind.CRITICAL : base.kind();
        if (readOnly(kind) && !readOnly(said.kind())) kind = Kind.STANDARD;
        Session next = new Session(task, decide(new Task(kind, risk, false, true, false), catalog), 0, 0, 0);
        String why = prev == null ? "inițializare" : (same ? "sesiune nouă" : "alt task") + ": " + label(prev) + " → " + label(next);
        return new Turn(next, why);
    }

    /** After a verified failed check: the step to recommend next, within the escalation limit. */
    static Turn verifiedFailure(Session s) {
        if (s.decision().action() != Action.ROUTE) return new Turn(s, null);
        Next n = next(s.decision(), s.step(), MAX_SAME_MODEL_RETRIES, s.escalations(), Failure.IMPLEMENTATION, false);
        if (n.stop()) return new Turn(s, null);
        Session up = new Session(s.task(), s.decision(), n.step(), s.escalations() + 1, s.riskRaises(), s.adaptive(), s.ran());
        return new Turn(up, "verificare picată: " + n.reason() + " recomandată " + label(s) + " → " + label(up) + CACHE_NOTE);
    }

    // ---- Virtual Lab ----

    /** Unfinished, so off. Deliberately not a setting: turning it on is a code change the user asks for. */
    static final boolean VIRTUAL_LAB_ENABLED = false;

    private static final Pattern VIRTUAL_LAB = Pattern.compile("virtual[-_ ]?lab", Pattern.CASE_INSENSITIVE);

    static boolean toolAllowed(String tool) {
        return tool != null && (VIRTUAL_LAB_ENABLED || !VIRTUAL_LAB.matcher(tool).find());
    }

    // ---- classification of a chat message ----

    private static Pattern words(String alternatives) {
        return Pattern.compile("\\b(?:" + alternatives + ")");
    }

    private static final Pattern CRITICAL_WORDS = words("securit|security|auth|autentific|parol|password|token(?!s\\b|i\\b|ii\\b|ilor\\b)|secret|credential"
        + "|migra|concurr|concuren|race condition|deadlock|integrit|corup|corrupt|permisiun|permission|passkey|cript|encrypt"
        + "|drop table|sterge[a-z]*\\b.{0,30}\\b(?:date|datele|baza|tabel)|delete (?:data|database|table)|billing|plata|payment"
        + "|rm -rf|reset --hard|force[- ]push|push --force|productie|production");
    private static final Pattern DESIGN_WORDS = words("arhitectur|architect|proiecteaz|design");
    private static final Pattern DEBUG_WORDS = words("debug|investig|intermitent|intermittent|stacktrace|stack trace|flaky");
    private static final Pattern REVIEW_WORDS = words("review|revizui|verifica");
    private static final Pattern TEST_WORDS = words("teste|unit test|tests\\b|test case");
    /** Something broken: not a question a read-only model should take. */
    private static final Pattern PROBLEM_WORDS = words("blocheaz|blocat|inghe|crash|lent|nu merge|nu functio|not work|broken");
    private static final Pattern CHANGE_WORDS = words("implement|adaug|add\\b|fix|repar|modific|refactor|schimb|sterge|delete"
        + "|remove|scrie|write|creeaz|create|instal|commit|merge|push|update|actualiz|ruleaz|run\\b|fa |fa-|bug|eroare|error"
        + "|muta|redenum|renam|move\\b|pune|rezolv|corect|optimiz|genere|completeaz|curat|elimin|inlocui|replace|publica|deploy|rescri|formate");
    private static final Pattern SUMMARY_WORDS = words("rezum|summar");
    private static final Pattern READ_WORDS = Pattern.compile(
        "^(?:ce |cum |de ce |unde |care |cat |explica|listeaza|arata|what |how |why |where |explain|list |show )");

    /** Lower case, without diacritics. */
    private static String plain(String s) {
        return Normalizer.normalize(s.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{M}", "").strip();
    }

    /**
     * A conservative reading of one chat message. It sees only this message, so a follow-up such as
     * "da, fă-o" is UNKNOWN risk on the standard route, whatever was discussed before.
     */
    static Task classify(String message, boolean plan) {
        String t = plain(message);
        Kind kind = Kind.STANDARD;
        Risk risk = Risk.UNKNOWN;
        if (CRITICAL_WORDS.matcher(t).find()) {
            kind = Kind.CRITICAL;
            risk = Risk.HIGH;
        } else if (plan || DESIGN_WORDS.matcher(t).find()) {
            kind = Kind.ARCHITECTURE;
            risk = Risk.MEDIUM;
        } else if (DEBUG_WORDS.matcher(t).find()) {
            kind = Kind.COMPLEX_DEBUG;
            risk = Risk.MEDIUM;
        } else if (REVIEW_WORDS.matcher(t).find()) {
            kind = Kind.REVIEW;
            risk = Risk.MEDIUM;
        } else if (TEST_WORDS.matcher(t).find()) {
            kind = Kind.TEST_GEN;
            risk = Risk.MEDIUM;
        } else if (!CHANGE_WORDS.matcher(t).find() && !PROBLEM_WORDS.matcher(t).find()) {
            if (SUMMARY_WORDS.matcher(t).find()) {
                kind = Kind.SUMMARY;
                risk = Risk.LOW;
            } else if (READ_WORDS.matcher(t).find()) {
                kind = Kind.EXPLORE;
                risk = Risk.LOW;
            }
        }
        // A chat message carries no acceptance criteria or test list: neither is assumed to be missing or present.
        return new Task(kind, risk, false, true, false);
    }

    private Router() {}
}
