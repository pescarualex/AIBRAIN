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

    static final String POLICY = "lot1-2026-12-17";

    enum Kind { SUMMARY, EXPLORE, GIT, SMALL_CHANGE, STANDARD, COMPLEX_DEBUG, ARCHITECTURE, TEST_GEN, REVIEW, CRITICAL }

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
                case GIT -> List.of(s("sonnet", "medium"));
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
            case GIT, STANDARD, TEST_GEN, REVIEW -> List.of(s("gpt-6.1-terra", "medium"), s("gpt-6.2-sol", "medium"));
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

    // ---- the route of a lot ----

    /**
     * The piece of work a message asks for (see {@link LotReader}). {@code asked}: the model the user
     * named for it, or null. {@code read}: a model read it with its context; the word rules otherwise.
     * {@code unfinished}: it goes on inside the last piece of work, so it needs that session (also when not known).
     */
    record Lot(Kind kind, Risk risk, String why, Step asked, boolean read, boolean unfinished) {}

    /** Work, as against a question or housekeeping: what is worth a new session or a comparison. */
    static boolean work(Kind kind) {
        return !readOnly(kind) && kind != Kind.GIT;
    }

    /** An agent's current route: the lot's decision, the step in use, and whether the last turn ran on it. */
    record Session(String task, Decision decision, int step, int escalations, boolean adaptive, int ran) {
        /** {@code on}: this turn runs on the router's model, at {@code step}. */
        Session running(boolean on) {
            return new Session(task, decision, step, escalations, on, on ? step : 0);
        }
    }

    private static final List<String> EFFORTS = List.of("low", "medium", "high", "xhigh", "max", "ultra");
    private static final List<List<String>> TIERS = List.of(List.of("haiku", "luna"), List.of("sonnet", "terra"),
        List.of("opus", "sol"), List.of("fable", "astra"));

    /** How much a step costs against others of its provider; -1 for a model we do not know. */
    static int rank(Step s) {
        for (int i = 0; i < TIERS.size(); i++)
            if (TIERS.get(i).stream().anyMatch(s.model()::contains))
                return i * 10 + Math.max(0, EFFORTS.indexOf(s.effort().isEmpty() ? "medium" : s.effort()));
        return -1;
    }

    static boolean readOnly(Kind kind) {
        return kind == Kind.SUMMARY || kind == Kind.EXPLORE;
    }

    private static final String ASKED = "cerut de tine";

    /**
     * The step this turn may run on, or null for the user's own model. The router only goes down: a
     * dearer model needs the user to name it. Work that changes files goes down only when the project
     * has a check to catch a bad result; what fails quietly (audits, unclear bugs) does not go down.
     */
    static Step applicable(Session s, Catalog catalog, Step own, boolean hasCheck) {
        Decision d = s.decision();
        if (d.action() != Action.ROUTE) return null;
        Step step = d.chain().get(s.step());
        if (d.reason().equals(ASKED)) return catalog.supports(step) ? step : null;
        if (d.risk() != Risk.LOW && d.risk() != Risk.MEDIUM) return null;
        boolean allowed = switch (d.kind()) {
            case SUMMARY, EXPLORE, GIT -> true;
            case REVIEW -> d.risk() == Risk.LOW;
            case SMALL_CHANGE, STANDARD, TEST_GEN -> hasCheck;
            case COMPLEX_DEBUG, ARCHITECTURE, CRITICAL -> false;
        };
        if (!allowed || step.local() || step.needsApproval() || !catalog.supports(step)) return null;
        return own != null && rank(step) >= 0 && rank(step) < rank(own) ? step : null;
    }

    /** The dearer model worth proposing for hard work, or null. Never run without the user naming it. */
    static Step harder(Session s, Lot lot, Step own) {
        Decision d = s.decision();
        if (!lot.read() || own == null || rank(own) < 0 || d.action() != Action.ROUTE
            || (lot.kind() != Kind.ARCHITECTURE && lot.kind() != Kind.CRITICAL)) return null;
        return rank(d.start()) > rank(own) ? d.start() : null;
    }

    /** {@code transition}: why the route differs from before (null = unchanged). */
    record Turn(Session session, String transition) {}

    private static Session own(String provider, String task, Lot lot, String reason) {
        return new Session(task, new Decision(provider, POLICY, lot.kind(), lot.risk(), Action.KEEP_MANUAL, List.of(),
            List.of(), reason, false), 0, 0, false, 0);
    }

    /**
     * The route for a turn, decided for its lot: the risk of one lot does not stay with the next.
     * A running session keeps its model for what costs less than rebuilding the prompt cache (a
     * question, a commit) or does as well on it (a review between fixes). A failed check or an
     * unhappy user moves the routed work one step up. {@code fresh}: no CLI session yet.
     */
    static Turn session(Session prev, String task, Lot lot, boolean fresh, boolean unhappy, Catalog catalog) {
        boolean routed = prev != null && prev.adaptive(), asked = routed && prev.decision().reason().equals(ASKED);
        if (lot.asked() != null)
            return new Turn(new Session(task, new Decision(catalog.provider(), POLICY, lot.kind(), lot.risk(), Action.ROUTE,
                List.of(lot.asked()), List.of(), ASKED, false), 0, 0, false, 0), ASKED);
        if (routed && lot.risk() != Risk.HIGH) {
            if (prev.step() > prev.ran()) return new Turn(prev, null);   // a failed check has moved it already
            if (unhappy) {
                Turn up = failure(prev, "rezultat nemulțumitor");
                return up.transition() != null ? up
                    : new Turn(own(catalog.provider(), task, lot, "rezultat nemulțumitor"), "rezultat nemulțumitor: modelul tău");
            }
        }
        boolean light = !work(lot.kind());
        if (!fresh && lot.risk() != Risk.HIGH) {
            if (light && !routed) return new Turn(own(catalog.provider(), task, lot, "rămâne pe modelul sesiunii"), null);
            if (routed && (light && (readOnly(lot.kind()) || !readOnly(prev.decision().kind()))
                    || lot.kind() == Kind.REVIEW && !asked && !readOnly(prev.decision().kind())))
                return new Turn(prev, null);
        }
        Session next = new Session(task, decide(new Task(lot.kind(), lot.risk(), false, true, false), catalog), 0, 0, false, 0);
        boolean same = prev != null && label(prev).equals(label(next));
        return new Turn(next, prev == null ? "inițializare" : same ? null : "alt lot: " + label(prev) + " → " + label(next));
    }

    private static String label(Session s) {
        if (s.decision().chain().isEmpty()) return s.decision().action().name();
        Step step = s.decision().chain().get(s.step());
        return step.model() + " " + step.effort();
    }

    /** After a failed check (or an unhappy user): the next step, within the escalation limit. */
    static Turn failure(Session s, String what) {
        if (s.decision().action() != Action.ROUTE) return new Turn(s, null);
        Next n = next(s.decision(), s.step(), MAX_SAME_MODEL_RETRIES, s.escalations(), Failure.IMPLEMENTATION, false);
        if (n.stop()) return new Turn(s, null);
        Session up = new Session(s.task(), s.decision(), n.step(), s.escalations() + 1, s.adaptive(), s.ran());
        return new Turn(up, what + ": " + n.reason() + " " + label(s) + " → " + label(up));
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

    private static final Pattern DESTRUCTIVE = words("rm -rf|reset --hard|force[- ]push|push --force|drop table"
        + "|delete (?:database|table)|sterge\\w* (?:toata )?baza de date");

    /** Cannot be taken back: high risk whatever else the message says. */
    static boolean destructive(String message) {
        return DESTRUCTIVE.matcher(plain(message)).find();
    }

    // "luna" and "sol" are also Romanian words: they count only after "modelul" or "gpt".
    private static final Pattern NAMED = Pattern.compile("(?<!nu )(?<!fara )\\b(?:cu|pe|folosi\\w*|folosesti|foloseste|treci la)\\s+"
        + "(?:(?:modelul\\s+)?(haiku|sonnet|opus|fable|terra|astra)|(?:modelul\\s+|gpt[-\\w.]*?)(luna|sol))\\b");

    /** The model of this provider the user named for the work ("continuă cu astra"), or null. */
    static Step named(String message, Catalog catalog) {
        var m = NAMED.matcher(plain(message));
        if (!m.find()) return null;
        String name = m.group(1) != null ? m.group(1) : m.group(2);
        for (Kind k : new Kind[]{Kind.CRITICAL, Kind.COMPLEX_DEBUG, Kind.STANDARD, Kind.SMALL_CHANGE, Kind.EXPLORE})
            for (Step s : chain(catalog.provider(), k))
                if (s.model().contains(name) && catalog.supports(s)) return s(s.model(), s.effort());
        return null;
    }

    private static final Pattern PLEASED = Pattern.compile("^(?:(?:ok|da|deci|acum)[,. ]+)*(?:super|perfect|nice|good|bravo|excelent"
        + "|foarte bine|bine lucrat|treaba buna|buna treaba|superb|genial|tare|merge perfect|arata bine)\\b.*", Pattern.DOTALL);
    private static final Pattern UNHAPPY = Pattern.compile("\\b(?:nu merge|nu mai merge|nu functioneaza|nu e bine|nu este bine|nu e in regula"
        + "|nu e ok|gresit|tot nu|nu ai (?:facut|rezolvat|reparat|terminat)|nu vad (?:rezultat|nimic|nici)|nu pot trece|a picat"
        + "|ai stricat|s-a stricat|inca (?:apare|pica)|la fel ca inainte)\\b");

    /** What the message says of the work before it: TRUE pleased, FALSE unhappy, null nothing. */
    static Boolean verdict(String message) {
        String t = plain(message);
        if (UNHAPPY.matcher(t).find()) return false;
        return PLEASED.matcher(t).matches() ? true : null;
    }

    /** Lower case, without diacritics. */
    static String plain(String s) {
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
