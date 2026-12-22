package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a turn ended (the CLI's side) apart from where that leaves the work (the user's side): a process that ended
 * well does not say the work is done. The work's state comes from what the agent declares in its last line, checked
 * against its own words, the turn's ending and the project's check. Without evidence it is UNKNOWN, never a guess.
 * {@code can}: what the agent says it can do now without what it {@code needs}; {@code asks}: its words name an approval
 * that is missing, whatever it declared; {@code unclear}: what it declared contradicts itself, is broken or is not where
 * a declaration stands, so nothing starts on it; {@code running}: what it says it left running; {@code background}: that, or
 * only words about it; {@code held}: why it may not go on although nobody asked for anything, for the user (Romanian).
 */
record TurnOutcome(Ending ending, State state, String remaining, String needs, Checks checks, boolean limitClaimed, boolean background,
                   String can, boolean asks, boolean unclear, String running, String held) {

    TurnOutcome(Ending ending, State state, String remaining, String needs, Checks checks, boolean limitClaimed, boolean background) {
        this(ending, state, remaining, needs, checks, limitClaimed, background, null, false, false, null, null);
    }

    enum Ending { FINAL_ANSWER, EMPTY, CANCELLED, TIMEOUT, PROVIDER_LIMIT, NETWORK, ERROR }

    enum State { COMPLETED, PARTIAL, BLOCKED, FAILED, AWAITING_APPROVAL, CANCELLED, UNKNOWN }

    /** INCONCLUSIVE: a check that ran out of time; it is still needed. */
    enum Checks { NONE, PENDING, PASS, FAIL, INCONCLUSIVE }

    private static final int LINE = 300;

    /** Asked of the agents in adaptive mode; {@link #strip} takes the line out before the answer is stored. */
    static final String HINT = """
        Last line: end your final answer with one line for AIBRAIN, which removes it before the user sees the answer:
        AIBRAIN-STATUS: {"status":"COMPLETED","remaining":"","needs":"","checks":"pass"}
        Write every field, "" for nothing: a missing one is read as not known. status is about ALL the work the user asked for, not this turn: COMPLETED (an investigation or an answer can be complete \
        without code), PARTIAL (work is left that you can do yourself), BLOCKED (something outside stops you), AWAITING_APPROVAL \
        (a permission, grant or decision of the user is missing). remaining: what is left, short; an operation outside \
        the project's files with its exact target, as the user named it. needs: the smallest thing the \
        user must do; what needs a permission is never yours to do, whatever else is left. can: only when something is needed and part \
        of the rest does not depend on it: that part, with status PARTIAL. running: a command, build, CI run or deploy you started that has not ended, \
        by name; leave it out when nothing runs. checks: pass, fail, pending or none, as they really ran. Do not stop with PARTIAL \
        while you can go on, and name a time or execution limit only if a tool reported it.
        """;

    /** An approval, by name. */
    private static final String CONSENTS = "(?:approvals?|permissions?|authori[sz]ations?|consent|sign-?offs?|go-?ahead|green light|clearance|blessing"
        + "|aprobar\\w*|acord(?:ul|ului)?|permisiun\\w*|autorizar\\w*|unda verde|incuviintar\\w*|consimtamant\\w*)\\b";
    /** What changes something outside the files of the work: never taken for the harmless part beside a missing approval. */
    private static final String OUTSIDE = "\\b(?:install\\w*|instal[aeiu]\\w*|set(?:ting)? up|setup|deploy\\w*|publish\\w*|publica\\w*|public|releas\\w*|lans\\w*|push\\w*|delet\\w*|remov\\w*|eras\\w*|wip(?:e|ing)|drop\\w*|purg\\w*"
        + "|clean(?:ing)? (?:up|out)|sterg\\w*|elimin\\w*|curat\\w*|migrat\\w*|migr(?:ez|ea)\\w*|merge (?:the|it|into|to)|merging|restart\\w*|reboot\\w*|reporn\\w*|upgrad\\w*|send\\w*|trimit\\w*|vm|virtual machines?)\\b";

    private static final Pattern STATUS = Pattern.compile("^ {0,3}(?:[*`_-]+\\s*)*AIBRAIN-STATUS\\b[\\s:*`_]*(\\{.*|\\[.*)?$"),
        FENCE = Pattern.compile("^ {0,3}(`{3,}(?=[^`]*$)|~{3,})(.*)$"), DECORATION = Pattern.compile("[\\s*`_]*");
    /** The longest a declaration written over several lines may be. */
    private static final int LINES = 12;
    private static final ObjectMapper STRICT = new ObjectMapper().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** One declaration in an answer: its lines {@code from} until {@code to}, and what it says (null: broken). */
    private record Found(int from, int to, JsonNode json) {}

    /** The declarations of an answer; a line in a code block, in a code span or in a quote is an example, not one. */
    private static List<Found> declarations(String[] lines) {
        List<Found> out = new ArrayList<>();
        String fence = null;
        for (int i = 0; i < lines.length; i++) {
            Matcher f = FENCE.matcher(lines[i]);
            if (f.matches()) {
                String mark = f.group(1);
                if (fence == null) fence = mark;
                else if (mark.charAt(0) == fence.charAt(0) && mark.length() >= fence.length() && f.group(2).isBlank()) fence = null;
                continue;
            }
            Matcher m = STATUS.matcher(lines[i]);
            if (fence != null || !m.matches() || inCode(lines, i)) continue;
            Found d = new Found(i, i + 1, null);
            StringBuilder b = new StringBuilder(m.group(1) == null ? "" : m.group(1));
            for (int j = i + 1; ; j++) {
                String t = b.toString().replaceAll("[\\s*`_]+$", "");
                try {
                    if (t.startsWith("{")) d = new Found(i, j, STRICT.readTree(t));
                    if (d.json() != null) break;
                } catch (Exception e) {
                    // not whole yet, or broken
                }
                if (j >= lines.length || j - i >= LINES || !t.isEmpty() && !t.startsWith("{") || t.isEmpty() && !lines[j].isBlank() && !lines[j].strip().startsWith("{")) break;
                b.append('\n').append(lines[j]);
                if (t.isEmpty()) b = new StringBuilder(b.toString().strip());
            }
            out.add(d);
            i = d.to() - 1;
        }
        return out;
    }

    /** Of a paragraph: what ends it besides a blank line. */
    private static final Pattern BLOCK = Pattern.compile("^ {0,3}(?:`{3,}[^`]*$|~{3,}|>|#{1,6}\\s).*");

    /**
     * The declaration on line {@code at} stands between backticks, as Markdown reads its paragraph: as many close a span as
     * open it, on the same line or on a later one. A span that begins above and ends inside the declaration is a stray
     * backtick, not an example of it.
     */
    private static boolean inCode(String[] lines, int at) {
        int first = at, end = at + 1;
        while (first > 0 && !lines[first - 1].isBlank() && !BLOCK.matcher(lines[first - 1]).matches()) first--;
        while (end < lines.length && !lines[end].isBlank() && !BLOCK.matcher(lines[end]).matches()) end++;
        String above = String.join("\n", List.of(lines).subList(first, at)), text = String.join("\n", List.of(lines).subList(first, end));
        int line = first == at ? 0 : above.length() + 1, mark = text.indexOf("AIBRAIN-STATUS", line);
        for (int i = 0; i < mark; i++) {
            if (text.charAt(i) == '\\') i++;
            else if (text.charAt(i) == '`') {
                int from = i, n = ticks(text, i), close = i + n;
                while (close < text.length() && ticks(text, close) != n) close += Math.max(1, ticks(text, close));
                i += n - 1;
                if (close >= text.length()) continue;      // never closed: plain backticks
                if (close > mark) {
                    int stop = text.indexOf('\n', mark);
                    return from >= line || close > (stop < 0 ? text.length() : stop) || DECORATION.matcher(text.substring(close, stop < 0 ? text.length() : stop)).matches();
                }
                i = close + n - 1;
            }
        }
        return false;
    }

    /** How many backticks stand together at {@code i}. */
    private static int ticks(String text, int i) {
        int n = i;
        while (n < text.length() && text.charAt(n) == '`') n++;
        return n - i;
    }

    /** The answer without its declarations; examples of one, and lines that only look like one, stay. */
    static String strip(String text) {
        if (text == null || !text.contains("AIBRAIN-STATUS")) return text;
        List<String> lines = new ArrayList<>(List.of(text.split("\r?\n", -1)));
        List<Found> found = declarations(lines.toArray(String[]::new));
        for (int i = found.size() - 1; i >= 0; i--) {
            Found f = found.get(i);
            if (f.json() != null || STATUS.matcher(lines.get(f.from())).replaceAll("$1").isEmpty()) lines.subList(f.from(), f.to()).clear();
        }
        return String.join("\n", lines).stripTrailing();
    }

    /** What the agent declares, and whether it can be relied on. */
    private record Said(JsonNode json, boolean unclear) {}

    /** Only the declaration that ends the answer counts. Another one that says something else, or a broken one, makes it unclear. */
    private static Said said(String text) {
        if (!text.contains("AIBRAIN-STATUS")) return new Said(null, false);
        String[] lines = text.split("\r?\n", -1);
        List<Found> found = declarations(lines);
        if (found.isEmpty()) return new Said(null, false);
        Found last = found.get(found.size() - 1);
        for (int i = last.to(); i < lines.length; i++) if (!DECORATION.matcher(lines[i]).matches()) return new Said(null, true);
        return new Said(last.json(), found.stream().anyMatch(f -> f.json() == null || !f.json().equals(last.json())));
    }

    // ---- the CLI's side ----

    private static final Pattern PROVIDER = Pattern.compile("usage limit|rate.?limit|limit reached|hit your .{0,20}limit|quota|too many requests|\\b429\\b|out of credits", Pattern.CASE_INSENSITIVE),
        NETWORK = Pattern.compile("network|connection|connect error|econn|enotfound|etimedout|timed out|stream disconnected|socket|dns|overloaded|\\b50[234]\\b|\\b529\\b", Pattern.CASE_INSENSITIVE);

    static Ending ending(boolean ok, String text, String error) {
        if (ok) return Agents.EMPTY.equals(text) ? Ending.EMPTY : Ending.FINAL_ANSWER;
        String e = error == null ? "" : error;
        if (e.contains(Agents.STOPPED_BY_USER)) return Ending.CANCELLED;
        if (e.startsWith("timeout după")) return Ending.TIMEOUT;
        if (PROVIDER.matcher(e).find()) return Ending.PROVIDER_LIMIT;
        return NETWORK.matcher(e).find() ? Ending.NETWORK : Ending.ERROR;
    }

    // ---- the work's side ----

    /** What can go on after a turn has ended. */
    private static final String OPERATION = "(?:ci|builds?|build-ul\\w*|buildul\\w*|tests?|teste\\w*|suite|suita|suitei|pipelines?|pipeline-ul\\w*|checks?|verificar\\w*|workflows?|jobs?|job-ul\\w*|commands?|comand\\w*|proces\\w*|runs?|rular\\w*|deploy\\w*|migra\\w*|compil\\w*|results?|rezultat\\w*|upload\\w*|download\\w*|script\\w*)\\b";
    /** Said by the agent of the work it was given; plain text, without diacritics. */
    private static final Pattern INCOMPLETE = Pattern.compile("\\b(?:(?:(?:task|bug)-\\d+|implementar\\w*|remedier\\w*|investigati\\w*|corecti\\w*|analiz\\w*|lucrar\\w*|sarcin\\w*|task\\w*|migrar\\w*|livrar\\w*|work|implementation|task)\\b.{0,40}\\b(?:raman|ramane|ramas\\w*|este|e|sunt|is|are|remains?)\\s+(?:inca\\s+|still\\s+)?(?:incomplet\\w*|neterminat\\w*|nefinalizat\\w*|partial\\w*|incomplete|unfinished)"
        + "|bug-\\d+\\b.{0,30}\\bnu (?:este|e|sunt) (?:inca )?(?:remediat|rezolvat|corectat|reparat)\\w*"
        + "|nu (?:este|e|sunt) (?:inca )?(?:gata|complet\\w*|terminat\\w*|finalizat\\w*|incheiat\\w*)\\b(?! de productie)"
        + "|nu am (?:terminat|finalizat|incheiat|reusit sa (?:termin|finalizez|inchei))|am finalizat doar|am terminat doar|doar partial"
        + "|(?:is|are) not (?:yet )?(?:complete|finished|done)|(?:have|has) not (?:been )?(?:finished|completed)|did(?: not|n't) finish|only partially)\\b"),
        APPROVAL = Pattern.compile("\\b(?:astept\\w*|necesita|cere|cer|am cerut|am nevoie de|e nevoie de|lipseste|fara|await\\w*|wait(?:ing)? for|needs?|requires?|requesting|requested|request|missing|pending|(?:cannot|can't|unable)\\b.{0,60}\\bwithout)\\b.{0,60}\\b(?:"
            + "aprobar\\w*|aprobi|acordul|permisiun\\w*|grant\\w*|autorizar\\w*|approval|permissions?|authori[sz]ation|elevation|sudo)\\b"
            + "|\\b(?:approval|permission|authori[sz]ation|aprobarea|permisiunea|acordul|autorizarea)\\b.{0,20}\\b(?:required|needed|missing|pending|necesar\\w*|lipseste)\\b"),
        /** What is left is the approval itself. */
        APPROVAL_FIRST = Pattern.compile("^(?:explicit |your |user |the )?(?:approval|permission|authori[sz]ation|aprobarea|acordul|permisiunea|autorizarea)\\b"),
        NO_APPROVAL = Pattern.compile("\\b(?:nu (?:mai )?(?:(?:e|este|am) nevoie de|necesita|cere)|(?:does|do) ?(?:not|n't) (?:need|require)|not (?:needed|required)|no(?: further| more)?|fara nicio) (?:\\w+ ){0,2}(?:aprobar\\w*|acord\\w*|permisiun\\w*|autorizar\\w*|approvals?|permissions?|authori[sz]ation)\\b"),
        /** Not a request: an approval already given, or what a program lets its users do. */
        GIVEN = Pattern.compile("(?<!once |until |unless |when |after |if )\\b(?:you|the user)(?: have|'ve)?(?: already)? (?:approved|authori[sz]ed|allowed|confirmed|granted|agreed)\\b"
            + "|(?<!nu |ce |daca |cand )\\b(?:ai|ati) (?:deja )?(?:aprobat|autorizat|confirmat|permis)\\b"
            + "|" + "\\b" + CONSENTS + " (?:ta |tau )?(?:was|has been|is|a fost|e|este) (?:already |deja )?(?:given|granted|received|obtained|primit\\w*|dat\\w*|acordat\\w*|obtinut\\w*)"
            + "|(?<!once |until |unless |when |if )\\b(?:i|we) (?:already )?(?:have|got|received) (?:your |the )?" + CONSENTS
            + "|(?:^|(?<=[.;,!?\\n]))\\s*(?:(?:i|we) )?(?:have )?\\w+ed (?:\\w+ ){0,4}(?:with|after) your " + CONSENTS + "|\\bam \\w+t\\b[^.;,!?\\n]{0,40}\\b(?:cu|dupa) " + CONSENTS + "(?: ta| tau)?"
            + "|\\b(?:with|after|following|cu|dupa) (?:your |the )?" + CONSENTS + "(?: ta| tau)?,? (?:(?:i|we) \\w+ed|am \\w+t)\\b"
            + "|\\b(?:lets?|allows?|enables?|helps?) (?:you|users?|the user)\\b[^.;!?\\n]*|\\b(?:iti|va|le) permite\\b[^.;!?\\n]*"),
        /** The user is asked for the word, or the work hangs on it: by who is spoken to and what for, not by a phrase. */
        REQUEST = Pattern.compile("\\byou\\b[^.;!?\\n]{0,40}\\b(?:approve|authori[sz]e|allow|permit|confirm|consent|agree|accept|sign off|green-?light)\\b"
            + "|\\b(?:aprobi|aprobati|autorizezi|confirmi|confirmati|permiti|permiteti|accepti|acceptati|validezi|incuviintezi|(?:esti|sunteti) de acord)\\b"
            + "|(?:^|[.;:!?\\n]\\s*|\\b(?:please|kindly|te rog(?: sa)?|va rog(?: sa)?),?\\s+)(?:approve|authori[sz]e|allow|permit|confirm|aproba|autorizeaza|autorizati|confirma|permite)\\b(?! (?:buttons?|screens?|dialogs?|flows?|ca)\\b)"
            + "|\\byour (?:\\w+ ){0,2}" + CONSENTS + "|\\b" + CONSENTS + " (?:\\w+ )?(?:ta|tau|dvs|dumneavoastra|utilizatorului)\\b"
            + "|\\b(?:until|unless|once|as soon as) you\\b|\\b(?:pana|(?:imediat|dupa|indata|odata) ce|cand|daca)\\b[^.;!?\\n]{0,20}\\b(?:esti|dai|dati|spui|zici)\\b"
            + "|(?:\\b(?:not|nu|until|unless|once|when|if|needs?|must|has to|have to|requires?|trebuie|necesita|pana|dupa ce|cand|daca|odata)|n't)\\b[^.;!?\\n]{0,25}\\b(?:approved|authori[sz]ed|signed off|aprobat\\w*|autorizat\\w*)\\b"
            + "|\\b(?:after|upon|once|until|pending|subject to|dupa|pana la) (?:\\w+ ){0,2}" + CONSENTS
            + "|\\b(?:may (?:i|we)|am i allowed|imi dai voie|am voie|is it (?:ok|okay|fine|all ?right)|(?:e|este) (?:ok|in regula) (?:sa|daca))\\b"
            + "|\\b(?:(?:should|shall|can|could) (?:i|we)|me to|sa)\\b[^.;!?\\n]{0,60}" + OUTSIDE + "[^.;!?\\n]*\\?"),
        OUTSIDE_WORK = Pattern.compile(OUTSIDE),
        /** Work in the project's own files, or only looking. */
        OWN_WORK = Pattern.compile("\\b(?:test\\w*|verif\\w*|check\\w*|document\\w*|read\\w*|citesc|citire\\w*|writ\\w*|scri\\w*|review\\w*|analy\\w*|analiz\\w*|investig\\w*|fix\\w*|repar\\w*|corect\\w*|refactor\\w*|implement\\w*|cod(?:e|ul)\\w*|compil\\w*|lint\\w*)\\b"),
        CLAUSE = Pattern.compile("[.;:,!?\\n]|\\b(?:and|then|but|apoi|si|iar|dar)\\b"),
        /** Words that name no operation. */
        VAGUE = Pattern.compile("pentru|inainte|before|after|explicit\\w*|proje\\w*|proie\\w*|with|from|this|that|then|them|apoi|your|user|work\\w*|lucr\\w*|task\\w*|sarcin\\w*|continu\\w*|proceed\\w*|once|until|remain\\w*|rest\\w*|need\\w*|nevoie|wait\\w*|astept\\w*|will|ready|please|have|poate|must|trebuie|here|when|cand|daca|step|next|last|unit\\w*"),
        /** In what the agent {@code needs}: the user's word, not a thing (a key, a machine). */
        CONSENT = Pattern.compile("\\b(?:aprob|acord|permisi|grant|autoriz|confirm|deci[dzs]|approv|permission|authori[sz]|consent|elevat|sudo|alege|choos|choice)"),
        LIMIT = Pattern.compile("\\blimit\\w*\\s+(?:maxim\\w*\\s+)?(?:de|ale?|a)?\\s*(?:executi\\w*|sesiun\\w*|timp\\w*|context\\w*|turul\\w*|turei|tur\\b|token\\w*|unelt\\w*|rulare)|\\b(?:execution|session|context|time|turn|token|tool)(?:[- ]\\w+)? (?:limit|budget)\\b|\\b(?:am ramas|ramas) fara (?:timp|context|tokeni)|\\bran out of (?:time|context|tokens)"),
        BACKGROUND = Pattern.compile("\\b(?:ruleaza|ruland|merge) (?:inca |acum )?in (?:fundal|background)|\\b(?:still|is|keeps) running(?: in the background)?\\b|\\binca (?:ruleaza|e in curs)\\b"
            // Waiting for an operation, an operation under way, and one whose end is not known.
            + "|\\b(?:wait(?:ing)? (?:for|on|until)|await\\w*)\\b.{0,30}\\b" + OPERATION + "|\\b(?:astept|asteptam|de asteptat|asteptarea|asteapta)\\b.{0,30}\\b" + OPERATION
            + "|\\b" + OPERATION + ".{0,25}\\b(?:in progress|in curs|queued|under way|not (?:yet )?(?:finished|completed|ended)|nu s-au? (?:terminat|incheiat|finalizat) inca|inca nu s-au? (?:terminat|incheiat|finalizat))\\b"
            + "|\\b(?:(?:do not|don't|not) (?:yet )?(?:know|sure|clear|known)|unknown|unclear|unsure|nu stiu|nu e clar|necunoscut) (?:whether|if|daca) .{0,40}\\b(?:finish\\w*|complet\\w*|ended|succeeded|terminat|incheiat|reusit|finalizat)\\b"),
        NOT_RUNNING = Pattern.compile("\\b(?:nothing|none|no \\w+|no longer|not|nimic(?: nu)?(?: mai)?|nu mai) (?:is |are )?(?:still |inca )?(?:running|ruleaza)\\b"),
        /** With checks pending: what is left is only their result. */
        RESULT = Pattern.compile("^(?:the |a |doar |only )?(?:final )?(?:ci\\b|results?\\b|rezultat\\w*|verific\\w*|checks?\\b|pipeline\\w*|(?:ci|tests?|build|suite) (?:results?|run|checks?)\\b)[^,;.]*$");

    /** What an agent starts and has to end; a server, or somebody else's review, is not one. */
    private static final String RUN = "\\b(?:ci|builds?|build-ul\\w*|buildul\\w*|tests?|teste\\w*|testul|suites?|suita|suitei|pipelines?|pipeline-ul\\w*|workflows?|workflow-ul\\w*|jobs?|job-ul\\w*|commands?|comand\\w*|process\\w*|proces\\w*"
        + "|scripts?|script\\w+|deploy\\w*|migra\\w*|compil\\w*|install\\w*|instal\\w*|uploads?|upload-ul|downloads?|download-ul|rular\\w*|runs?|benchmark\\w*)\\b", GOING = "(?:in progress|under way|queued|in curs|in executie|in desfasurare)";
    private static final Pattern SUBJECT = Pattern.compile(RUN),
        /** Said of now, and not only that it is awaited. */
        ACTIVE = Pattern.compile("\\b(?:still|currently|inca|acum) (?:\\w+ )?(?:running|executing|ruleaza)\\b|\\b(?:running|executing|ruleaza) (?:\\w+ )?(?:still|now|inca|acum|in continuare|(?:in )?(?:the )?background|in fundal)\\b"
            + "|" + RUN + "[^\\n]{0,40}(?:\\b(?:is|are|keeps|still)|'s|'re)\\s+(?:\\w+ )?(?:running|executing|building|compiling|deploying)\\b(?! (?:successfully|fine|correctly|cleanly|green|on|under|with|every|daily))"
            + "|" + RUN + "[^\\n]{0,40}\\b" + GOING + "\\b"
            + "|" + RUN + "[^\\n]{0,30}(?:\\b(?:not|nu)|n't)\\b[^\\n]{0,15}\\b(?:finished|completed|ended|done|terminat|incheiat|finalizat)\\b"
            + "|\\b(?:wait\\w*|await\\w*|astept\\w*)\\b[^\\n]{0,40}(?:" + RUN + "[^\\n]{0,20}\\b(?:finish|complete|end|termine|incheie)\\b|\\b(?:termine|incheie)\\b[^\\n]{0,20}" + RUN + ")"
            + "|\\b(?:started|launched|triggered|kicked off|pornit|lansat)\\b[^\\n]{0,40}" + RUN + "[^\\n]{0,20}\\b(?:in the background|in fundal|in background)\\b"),
        /** Not now, not running, or somebody else's. */
        NOT_NOW = Pattern.compile("(?:\\b(?:not|no longer|nothing|none|no \\w+|nu|nu mai|nimic\\w*)|n't)\\b[^\\n]{0,30}\\b(?:running|executing|ruleaza|" + GOING + ")\\b"
            + "|\\b(?:was|were|era|erau|while|whenever|when|if|whether|until|cat timp|cand|daca|pana|every|daily|review\\w*|revizi\\w*|independent\\w*|audit\\w*)\\b"),
        SERVES = Pattern.compile("\\b(?:server\\w*|worker\\w*|servic\\w*|serviciu\\w*|daemon\\w*|app|application|aplicati\\w*|site\\w*|container\\w*|vm|machine|masina\\w*)\\b"),
        OVER = Pattern.compile("\\b(?:finished|completed|passed|succeeded|ended|failed|terminat|incheiat|trecut|reusit|picat|esuat)\\b"),
        SHOWN = Pattern.compile("(?s)`{3}.*?`{3}|`[^`\\n]*`|\"[^\"\\n]*\"|\\u201e[^\\u201d\\n]*\\u201d|\\u201c[^\\u201d\\n]*\\u201d");

    /**
     * By its own words something it started has not ended: said of now, clause by clause, and not taken back further on by
     * the end of the same thing. A result that is only awaited, or a review by others, does not keep finished work open.
     */
    private static boolean active(String plain) {
        boolean active = false;
        List<String> what = List.of();
        for (String c : CLAUSE.split(SHOWN.matcher(plain).replaceAll(" it "))) {
            Matcher m = ACTIVE.matcher(c);
            List<String> of = SUBJECT.matcher(c).results().map(x -> x.group().length() > 4 ? x.group().substring(0, 4) : x.group()).toList();
            if (m.find()) {
                if (NOT_NOW.matcher(c.substring(Math.max(0, m.start() - 40), m.end())).find() || of.isEmpty() && SERVES.matcher(c).find()) continue;
                active = true;
                what = of;
            } else if (active && OVER.matcher(c).find() && !NOT_NOW.matcher(c).find() && (what.isEmpty() || of.isEmpty() ? of.isEmpty() : of.stream().anyMatch(what::contains))) active = false;
        }
        return active;
    }

    /** The agent says a limit stopped it. True only of what it says: nothing here confirms it. */
    static boolean claimsLimit(String text) {
        return text != null && LIMIT.matcher(Router.plain(text)).find();
    }

    /** Named as work in the project's own files, or as only looking. */
    static boolean ownWork(String plain) { return OWN_WORK.matcher(plain).find() || Operation.inCode(plain); }

    /** Every part of it is named, and one at least is work in the project's own files. */
    private static boolean known(String remaining) {
        if (remaining == null || !ownWork(Router.plain(remaining))) return false;
        for (String c : CLAUSE.split(Router.plain(remaining))) if (!c.isBlank() && !ownWork(c) && names(c).isEmpty()) return false;
        return true;
    }

    private static final Pattern STILL_LEFT = Pattern.compile("\\b(?:remain\\w*|left to|still (?:to|have to|need)|next (?:step|is)|raman\\w*|ramas\\w*|urmeaz\\w*|mai (?:e|este|am|trebuie|raman\\w*))\\b");

    /**
     * What an automatic turn would do outside the project's files without an order of the user. Said in what is left; in a
     * question; and, when the declaration does not say what is left, wherever the answer says that something is.
     */
    private static List<String> uncovered(String remaining, String prose, List<String> orders) {
        List<String> out = new ArrayList<>(Operation.uncovered(remaining, orders));
        boolean told = remaining != null && ownWork(Router.plain(remaining));
        for (String s : prose.split("(?<=[.;!?\\n])"))
            if (s.strip().endsWith("?") || !told && STILL_LEFT.matcher(s).find()) out.addAll(Operation.uncovered(REPORTED.matcher(s).replaceAll(" "), orders));
        return out;
    }

    /**
     * {@code plan}: a plan waits for the user whatever it says. {@code checked}: the project's check runs after this turn.
     */
    static TurnOutcome of(boolean ok, String text, String error, boolean plan, boolean checked) {
        return of(ok, text, error, plan, checked, false);
    }

    /** @param review the answer judges other work: "the fix is incomplete" is then its result, not its own state */
    static TurnOutcome of(boolean ok, String text, String error, boolean plan, boolean checked, boolean review) {
        return of(ok, text, error, plan, checked, review, List.of());
    }

    /** @param orders what the user's own messages ordered outside the project's files ({@link Operation#hear}) */
    static TurnOutcome of(boolean ok, String text, String error, boolean plan, boolean checked, boolean review, List<String> orders) {
        Ending ending = ending(ok, text, error);
        if (ending != Ending.FINAL_ANSWER)
            return new TurnOutcome(ending, switch (ending) {
                case CANCELLED -> State.CANCELLED;
                case PROVIDER_LIMIT -> State.BLOCKED;
                case ERROR -> State.FAILED;
                default -> State.UNKNOWN;     // what it did is not known: nothing goes on by itself
            }, null, ending == Ending.PROVIDER_LIMIT ? "așteaptă resetarea limitei de utilizare a providerului" : null, Checks.NONE, false, false);
        Said declared = said(text);
        JsonNode said = declared.json();
        String words = strip(text), plain = Router.plain(words).replaceAll("[*_`]", "");
        boolean limit = LIMIT.matcher(plain).find(), background = runs(plain);
        String remaining = line(said, "remaining"), needs = line(said, "needs"), running = line(said, "running");
        State state = State.UNKNOWN;
        try {
            if (said != null) state = State.valueOf(said.path("status").asText().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            // not one of ours
        }
        boolean open = !review && INCOMPLETE.matcher(plain).find();
        if (state == State.UNKNOWN && APPROVAL.matcher(plain).find() && open) state = State.AWAITING_APPROVAL;
        else if (state == State.UNKNOWN && open) state = State.PARTIAL;
        // "Gata", with work left or something still running by its own words, is not done.
        boolean active = active(Router.plain(words)) || needs != null && active(Router.plain(needs));
        if (state == State.COMPLETED && (remaining != null || running != null || active || open && said != null)) {
            state = State.PARTIAL;
            background |= active;
        }
        if (declared.unclear() && state == State.COMPLETED) state = State.UNKNOWN;
        if (state == State.CANCELLED || state == State.FAILED) state = State.UNKNOWN;   // not the agent's to say of a turn that ended well
        if (plan) state = State.AWAITING_APPROVAL;
        boolean pending = said != null && said.path("checks").asText("").equalsIgnoreCase("pending");
        background |= running != null || remaining != null && runs(Router.plain(remaining)) || needs != null && runs(Router.plain(needs))
            || pending && state != State.COMPLETED && (remaining == null || RESULT.matcher(Router.plain(remaining)).find());
        Checks checks = checked ? Checks.PENDING : said == null ? Checks.NONE : switch (said.path("checks").asText("").toLowerCase(java.util.Locale.ROOT)) {
            case "pass" -> Checks.PASS;
            case "fail" -> Checks.FAIL;
            case "pending" -> Checks.PENDING;
            default -> Checks.NONE;
        };
        if (state == State.COMPLETED && checks == Checks.FAIL) state = State.PARTIAL;
        String can = said == null ? null : line(said, "can");
        // Words only stop: what the agent quotes, or tells of a page, is not said to the user.
        String prose = Router.plain(SHOWN.matcher(words).replaceAll(" it ")).replaceAll("[*_`]", "");
        List<String> outside = uncovered(remaining, prose, orders);
        boolean asks = !outside.isEmpty() || asks(prose) || remaining != null && (asks(Router.plain(remaining)) || APPROVAL_FIRST.matcher(Router.plain(remaining)).find());
        // Nothing says that it needs no approval, and what is left is not known to be work in the project's own files.
        boolean unknown = state == State.PARTIAL && said != null && !said.has("needs") && !known(remaining) && checks != Checks.FAIL
            || state == State.PARTIAL && said != null && !said.has("needs") && !Operation.uncovered(remaining, List.of()).isEmpty();
        if (can != null && !Operation.uncovered(can, needs == null ? orders : List.of()).isEmpty()) can = null;
        if (can != null && needs == null && unknown && !ownWork(Router.plain(can))) can = null;
        if (can != null && !(asks || needs != null && consent(Router.plain(needs))
                ? apart(Router.plain(can), needs == null ? "" : Router.plain(needs), remaining == null ? "" : Router.plain(remaining), plain)
                : independent(Router.plain(can), needs == null ? "" : Router.plain(needs)))) can = null;
        // It goes on with that part only, told that the rest is not approved.
        if (can != null && needs == null && !outside.isEmpty()) needs = "comanda ta pentru „" + outside.get(0) + "”";
        else if (asks && can != null && needs == null) needs = "acordul cerut în răspuns";
        else if (unknown && can != null && needs == null) needs = "nu a spus ce îi trebuie pentru rest";
        // What it needs from the user decides, not that it says it could go on; only a part named apart may.
        if (state == State.PARTIAL && needs != null && can == null) state = consent(Router.plain(needs)) ? State.AWAITING_APPROVAL : State.BLOCKED;
        String held = !outside.isEmpty() ? "ce urmează e în afara fișierelor proiectului și nu e cerut de tine exact așa: „" + outside.get(0) + "”"
            : unknown ? "agentul nu a spus dacă are nevoie de ceva, iar ce rămâne nu e destul de clar" : null;
        return new TurnOutcome(ending, state, remaining, needs, checks, limit, background, can, (asks || unknown) && can == null, declared.unclear(), running, held);
    }

    private static boolean runs(String plain) {
        return BACKGROUND.matcher(NOT_RUNNING.matcher(plain).replaceAll(" ")).find();
    }

    /** What the agent {@code needs} is the user's word. */
    private static boolean consent(String needs) {
        return CONSENT.matcher(needs).find() || asks(needs);
    }

    private static boolean asks(String plain) {
        StringBuilder b = new StringBuilder();
        // "Do I have your permission?" is not "I have your permission".
        for (String s : NO_APPROVAL.matcher(plain).replaceAll(" ").split("(?<=[.;!?\\n])")) b.append(s.strip().endsWith("?") ? s : GIVEN.matcher(s).replaceAll(" "));
        String open = REPORTED.matcher(b).replaceAll(" ");
        return APPROVAL.matcher(open).find() || REQUEST.matcher(open).find() || directed(open);
    }

    /** What a text, a page or a screen says is not said to the user. */
    private static final Pattern REPORTED = Pattern.compile("\\b(?:manual\\w*|docs?|document\\w*|page|pagina|guide|ghid\\w*|readme|help|ajutor\\w*|section|sectiun\\w*|article|articol\\w*|policy|politic\\w*|screen|ecran\\w*|dialog\\w*|tutorial\\w*|example|exempl\\w*|spec\\w*)\\b"
            + "[^.;!?\\n]*\\b(?:explains?|describes?|says?|states?|shows?|lists?|includes?|mentions?|covers?|tells?|reads?|contains?|explica|descrie|spune|arata|contine|include|mentioneaza|prezinta|zice)\\b[^.;!?\\n]*[.;!?]?"),
        TO_USER = Pattern.compile("\\?|\\b(?:please|kindly|te rog|va rog|imi|nevoie|(?:give|grant|get) (?:me|us)|(?:da|dati|dai)-?(?: )?(?:mi|ne)|(?:i|we) (?:\\w+ )?(?:need|require|want|would like|lack|await|have no|(?:do not|don't) have))\\b"), CONSENT_WORD = Pattern.compile("\\b" + CONSENTS);

    /** A sentence that names an approval and is said by the agent to the user. */
    private static boolean directed(String open) {
        for (String s : open.split("(?<=[.;!?\\n])")) if (CONSENT_WORD.matcher(s).find() && TO_USER.matcher(s).find()) return true;
        return false;
    }

    /**
     * An approval is missing: what the agent says it {@code can} do meanwhile is taken only when it is clearly something
     * else than what waits. What waits is named by {@code needs} and by the clauses that ask; if nothing names it, it may be
     * all that {@code remaining} has beside {@code can}. In doubt it is not apart: the user is asked, not the agent believed.
     */
    private static boolean apart(String can, String needs, String remaining, String words) {
        if (CONSENT.matcher(can).find() || OUTSIDE_WORK.matcher(can).find()) return false;
        List<String> mine = names(can), waits = names(needs), left = names(remaining);
        for (String clause : CLAUSE.split(remaining + "\n" + words)) if (asks(clause)) waits.addAll(names(clause));
        if (mine.isEmpty() || common(mine, waits)) return false;
        List<String> others = left.stream().filter(w -> !common(mine, List.of(w))).toList();
        return OWN_WORK.matcher(can).find() ? !waits.isEmpty() || !others.isEmpty() : common(mine, left) && common(others, waits);
    }

    /** The words of a text that name something. */
    private static List<String> names(String plain) {
        List<String> out = new ArrayList<>();
        for (String w : plain.split("\\W+")) if (w.length() >= 4 && !VAGUE.matcher(w).matches() && !CONSENT.matcher(w).find()) out.add(w);
        return out;
    }

    /** One word of each begins the same: "tests" and "testele", "install" and "installation". */
    private static boolean common(List<String> a, List<String> b) {
        for (String x : a) for (String y : b) {
            int n = Math.min(5, Math.min(x.length(), y.length()));
            if (x.regionMatches(0, y, 0, n)) return true;
        }
        return false;
    }

    /** What the agent {@code can} do is not what it {@code needs} an approval for: no word of substance in common. */
    private static boolean independent(String can, String needs) {
        if (CONSENT.matcher(can).find()) return false;
        for (String w : needs.split("\\W+")) {
            if (w.length() < 5 || w.matches("pentru|inainte|before|after|explicit|project|proiect\\w*") || CONSENT.matcher(w).find()) continue;
            if (Pattern.compile("\\b" + w.substring(0, 5)).matcher(can).find()) return false;
        }
        return true;
    }

    private static String line(JsonNode said, String field) {
        if (said == null) return null;
        String t = said.path(field).asText("").replaceAll("\\s+", " ").strip();
        if (t.isEmpty() || List.of("-", "none", "nimic", "n/a", "null", "—").contains(t.toLowerCase(java.util.Locale.ROOT))) return null;
        return t.length() <= LINE ? t : t.substring(0, LINE - 1) + "…";
    }

    /** For the user, in Romanian. */
    static String name(State s) {
        return switch (s) {
            case COMPLETED -> "terminată";
            case PARTIAL -> "parțială";
            case BLOCKED -> "blocată";
            case FAILED -> "eșuată";
            case AWAITING_APPROVAL -> "așteaptă acordul tău";
            case CANCELLED -> "oprită";
            case UNKNOWN -> "neconfirmată";
        };
    }
}
