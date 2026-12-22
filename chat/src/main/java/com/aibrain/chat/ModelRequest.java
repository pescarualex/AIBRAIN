package com.aibrain.chat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a message orders about the model and the effort, in the user's words (Romanian or English). Pure rules, read
 * for one provider at a time: {@code @claude} never gets a Codex model, nor the other way round. Only an order counts:
 * a name in a quote, a log, code, a question, a comparison or a report of what ran is not one. What was seen and not
 * taken comes back in {@code hint}; what cannot be done, in {@code problem}: never another model in its place.
 */
record ModelRequest(Action action, String model, String effort, int shift, Scope scope, String problem, String hint, String rest) {

    enum Action {
        /** No order. */
        NONE,
        /** This model; {@code effort} null = the user's configured one. */
        SELECT,
        /** The model stays, the effort changes: to {@code effort}, or {@code shift} levels up or down. */
        EFFORT,
        /** What runs now stays. */
        KEEP,
        /** The router chooses again. */
        AUTO,
        /** The user's own configuration. */
        CONFIGURED
    }

    /** How long the order holds; SESSION: every piece of work of the thread, until /new. */
    enum Scope { TURN, ASSIGNMENT, SESSION }

    boolean any() { return action != Action.NONE; }

    private static ModelRequest none(String problem, String hint, String rest) {
        return new ModelRequest(Action.NONE, null, null, 0, Scope.ASSIGNMENT, problem, hint, rest);
    }

    // ---- words (lower case, without diacritics) ----

    private static final String NAMES = "haiku|sonnet|opus|fable|luna|terra|sol|astra";
    private static final Set<String> CLAUDE = Set.of("haiku", "sonnet", "opus", "fable");
    /** Romanian words too: they need an order and nothing else after them. */
    private static final Set<String> WORDS = Set.of("sol", "luna");

    private static final String LEVEL = "extra high|x-?high|very high|high|medium|low|max(?:im(?:um|a|al)?)?|ultra";
    /** Said only of an effort: "mare" after a model alone means nothing. */
    private static final String NIVEL = LEVEL + "|foarte (?:mare|ridicat)|mare|ridicat|inalt|mediu|mic|scazut|redus|minim(?:um|a|al)?";
    private static final String REASONING = "(?:reasoning(?:-?ul(?:ui)?)?(?:[ -]effort)?|effort(?:-?ul(?:ui)?)?|efort(?:ul(?:ui)?)?|rationament(?:ul(?:ui)?)?|gandire(?:a)?)"
        + "(?:\\s+de\\s+(?:rationament|gandire|reasoning))?";

    private static final Pattern MODEL = Pattern.compile(
        "(?<![\\w./-])(?:(?:the\\s+)?(?:modelul(?:ui)?|model)\\s+)?(?:"
        + "(?<claude>claude-(?<cname>haiku|sonnet|opus|fable)(?:-\\d+)+(?:\\[1m])?)"
        + "|gpt[- ]?(?<gver>\\d+(?:\\.\\d+)?)[- ]?(?<gname>luna|terra|sol|astra)"
        + "|(?<gpt>gpt[- ]?\\d[\\w.]*(?:-[a-z]\\w*)*)"
        + "|(?:claude\\s+|gpt[- ])?(?<name>" + NAMES + ")(?:\\s+(?<ver>\\d+\\.\\d+))?"
        + ")(?![\\w/]|-\\w|\\.\\w)");
    private static final Pattern AFTER = Pattern.compile(
        "^\\s*(?:"
        + "[(/,:-]?\\s*(?:(?:cu|with|pe|la|at|on)\\s+)?(?<bare>" + LEVEL + ")(?:\\s+" + REASONING + ")?"
        + "|[(/,:-]?\\s*(?:(?:cu|with|si|and|pe|la|at)\\s+)?(?:un\\s+)?" + REASONING + "\\s*(?:de\\s+|la\\s+|pe\\s+|to\\s+|at\\s+|is\\s+|=\\s*|:\\s*)?(?:nivel(?:ul)?\\s+|level\\s+)?(?<said>" + NIVEL + ")"
        + ")\\b(?![- ]*(?:risk|risc|priorit|quality|level risk))");
    private static final Pattern EFFORT = Pattern.compile(
        REASONING + "\\s*(?:mai\\s+)?(?:de\\s+|la\\s+|pe\\s+|to\\s+|at\\s+|=\\s*|:\\s*)?(?:nivel(?:ul)?\\s+|level\\s+)?(?<a>" + NIVEL + ")\\b"
        + "|\\b(?<b>" + NIVEL + ")\\s+" + REASONING);

    private static final String ORDER = "(?:continuam|continua|continue|foloseste|folosim|folosesti|folosi|utilizeaza|utilizezi|use|using|folosind|utilizand|treci|trecem|"
        + "comuta|schimba|schimbam|mergi|mergem|ruleaza|lucreaza|porneste|reia|resume|switch|change|go|run|work|proceed|keep|pastreaza|ramai|ramane|stay|"
        + "revino|revin|intoarce-te|return|seteaza|pune|set|vreau|alege|choose|pick|select|selecteaza"
        + "|mareste|creste|ridica|increase|raise|reduce|scade|coboara|micsoreaza|lower|decrease)";
    /** What may stand before an order in its clause. */
    private static final Pattern LEAD = Pattern.compile("^(?:(?:ok(?:ay)?|da|yes|super|perfect|bine|bun|acum|deci|te rog|please|hai(?:de)?|sa|si|and|apoi|then"
        + "|now|dar|but|ci|vreau|as vrea|as dori|poti|can you|could you|would you|i want(?: you)? to|you (?:can|should)|let'?s|gata|exact|mersi|multumesc|claude|codex|@\\w+"
        + "|de acum(?: inainte| incolo)?|from now on|mai departe|pentru (?:asta|acest task|aceasta lucrare|lucrarea asta)|for this(?: task| work)?|in continuare"
        + "|doar|numai|just|only|acum|imi|sa-mi|to|\\d+[.)]|[-*])[\\s,:]*)*$");
    private static final Pattern ORDERED = Pattern.compile("\\b" + ORDER + "\\b(?<between>[^.!?]*)$");
    private static final Pattern BETWEEN = Pattern.compile("^(?:\\s+(?:te rog|please|lucrul|lucrarea|work|working|mai departe|either|fie|whichever(?: of)?|one of|between|intre|(?:unul |oricare )?dintre|implementarea|remedierea|task-?ul|treaba|totul|tot|asta|this|it"
        + "|modelul|model|the|inapoi|back|over|doar|acum|now|inainte|to|sa|un|a|si|and|remedierile|analiza|investigatia|execution|the work|cu|with|pe|on|la|in|to|de la|din|from|" + NAMES + "|medium|high|low|xhigh|max|mode|modul|mod)\\b,?)*\\s*$");
    private static final Pattern WITH = Pattern.compile("(?:^|\\s)(?:cu|pe|with|on|using|folosind|utilizand)\\s+$");
    private static final Pattern FROM = Pattern.compile("(?:^|\\s)(?:de la|de pe|din|from|instead of|in loc de|rather than|decat|nu)\\s+$");

    private static final Pattern NEGATED = Pattern.compile("\\b(?:nu|fara|not|don'?t|do not|without|never|stop using|niciodata|evita|avoid|instead of|in loc(?:ul)? de|rather than|decat|except|in afara de)\\b");
    /** A report or a comparison, not an order. */
    private static final Pattern REPORT = Pattern.compile("\\b(?:am|ai|au|a)\\s+(?:mai\\s+|tot\\s+)?\\w+(?:at|it|ut|st|s|t)\\b|\\b(?:era|erau|fusese|mergea|rula|was|were|did|didn'?t|ran|used to|has been|had|compar\\w*|versus|vs|fata de|diferent\\w*|difference"
        + "|mai (?:bun|ieftin|scump|slab|rapid|lent)|better|cheaper|worse|than|spune|zice|scrie ca|scria|says|said|documentati\\w*|documentation|docs|readme|log(?:ul|uri|urile)?|exempl\\w*|example"
        + "|mesajul(?! (?:asta|acesta))|(?<!this )message|expresia|fraza|textul|phrase|costa|costs?|parerea|parere|daca|if)\\b");
    /** The model as a thing in the project, not as the one that works. */
    private static final Pattern ABOUT = Pattern.compile("\\b(?:in|into|la|din|to)\\s+(?:fisierul|config\\w*|cod(?:ul)?|code|readme|documentati\\w*|teste?\\w*|tests?|aplicati\\w*|app|json|yaml|toml|setari\\w*|settings|meniu\\w*|menu|lista|list|tabel\\w*|table|formular\\w*|dropdown|ui|api)\\b"
        + "|\\b(?:parametrul?|optiunea|optiune|butonul?|option|button|parameter|flag|enum|constanta)\\b");
    private static final Pattern POLITE = Pattern.compile("^(?:ok[, ]+)?(?:poti|ai putea|vrei|can you|could you|would you|will you|please)\\b");

    private static final Pattern AUTO = Pattern.compile("\\b(?:revino|treci|inapoi|intoarce-te|foloseste|lasa|activeaza|vreau|use|switch|back|return|go|let|re-?enable|resume)\\b.{0,40}?"
        + "\\b(?:(?:selecti\\w*|rutare\\w*|alegere\\w*|modul|routing|selection|mode|routare\\w*)\\s+automat\\w*|automat(?:a|ic)?\\b(?! (?:test|build|commit|check))|automatic (?:routing|selection|mode|model)|auto (?:mode|routing)|routerul(?:ui)? (?:sa (?:aleaga|decida)|automat|adaptiv)|the router (?:choose|decide|pick))"
        + "|\\balege (?:tu|singur) modelul\\b|\\bmodel(?:ul)? automat\\b");
    private static final String GOES_ON = "(?:for (?:this|that|now|it|me|all|everything|the (?:rest|next|remaining))\\b|to (?:finish|continue|complete|verify|check|fix|review|do)\\b|de (?:acum|data asta|aici)\\b)";
    /** The user's own configuration, in the words that can only be about it, and "the default model" only where nothing makes it the project's. */
    private static final Pattern MINE = Pattern.compile("\\b(?:"
        + "(?:modelul(?: (?:meu|obisnuit|implicit|configurat|setat))* (?:meu|(?:configurat|setat) de mine)(?: (?:obisnuit|implicit|configurat|setat))*|modelul configurat"
        + "|modelul (?:din (?:configurati[ea]|setari(?:le)?)|pe care l-?am (?:configurat|setat|pus))(?: (?:mea|mele))?|configurati[ae] mea(?: implicita)?|setarile mele(?: de model| implicite)?"
        + "|my (?:(?:own|configured|default|usual|normal|regular|original) )*(?:model|config(?:uration)?|settings|defaults?)|(?:the )?configured (?:default )?(?:model|defaults?)"
        + "|the model (?:i(?: have| had|'ve)? (?:configured|set)|(?:set |configured )?(?:from|in) my (?:config(?:uration)?|settings)))"
        + "(?: (?:and|si) (?:reasoning |its )?(?:effort|efort)\\w*)?\\b(?! (?:(?!" + GOES_ON + ")(?:de|to|for)|din|pentru date|care|class(?:es)?|files?|pages?|tables?|entity)\\b)"
        + "|(?:modelul (?:implicit|setat|obisnuit)|the (?:default|usual|original) model)\\b(?=\\s*(?:[,.;!)\\n]|$)|\\s+(?:" + GOES_ON + "|(?:again|now|instead|please|and|si|with|cu|acum|iar|apoi|mai departe|in continuare|te rog|" + LEVEL + ")\\b|pentru (?:asta|acest\\w*|aceasta|restul|tot|toat\\w*|verific\\w*|lucrar\\w*|urmato\\w*)\\b))"
        + ")");
    private static final Pattern RESTORED = Pattern.compile("\\b(?:restore|reset|restaureaza|reseteaza|inapoi)\\b");
    private static final Pattern SAME = Pattern.compile("\\b(?:acelasi model|aceleasi setari|modelul (?:curent|actual|acesta|asta)|same model|(?:the )?current model|same (?:settings|configuration))\\b");
    private static final Pattern UP = Pattern.compile("\\b(?:mareste|creste|ridica|increase|raise|mai mare|mai mult|higher|more)\\b"),
        DOWN = Pattern.compile("\\b(?:reduce|scade|coboara|micsoreaza|lower|decrease|mai mic|mai putin|less)\\b"),
        THINK = Pattern.compile("\\b" + REASONING + "\\b");

    private static final Pattern TURN = Pattern.compile("\\b(?:(?:doar|numai|just|only)\\s+(?:pentru\\s+|for\\s+|in\\s+)?(?:acum|(?:mesajul|turul|raspunsul|pasul) (?:asta|acesta)|tura asta|de data asta|now|this (?:turn|message|time|answer|reply|once)|once)|o singura data|just once)\\b"),
        SESSION = Pattern.compile("\\b(?:(?:pentru |in |pe )?(?:toata sesiunea|intreaga sesiune|sesiunea asta|tot firul|firul asta)|(?:for |in )?(?:the (?:whole|entire|rest of the) (?:session|thread)|this (?:session|thread))|de acum (?:inainte|incolo)|mereu|intotdeauna|from now on|always)\\b");

    /** Longer messages carry documents: only their opening and closing lines can give the order. */
    private static final int LONG = 1200, OPENING = 400, CLOSING = 250;

    static ModelRequest parse(String message, String agent) {
        String text = spoken(message);
        String far = "";
        if (text.length() > LONG) {
            int end = text.lastIndexOf('\n', OPENING), from = text.indexOf('\n', text.length() - CLOSING);
            end = end < 0 ? OPENING : end;
            from = from < 0 ? text.length() - CLOSING : from;
            far = text.substring(end, from);
            text = text.substring(0, end) + "\n" + text.substring(from);
        }
        ModelRequest r = read(text, agent, true);
        if (!r.any() && r.problem() == null && r.hint() == null && !far.isEmpty()) {
            ModelRequest inside = read(far, agent, false);
            if (inside.any())
                return none(null, "am văzut „" + inside.said() + "” în mijlocul unui text lung și nu l-am luat drept comandă", r.rest());
        }
        return r;
    }

    /** The model named belongs to the other provider: in a message to both, the other agent takes it. */
    boolean foreign() { return problem != null && problem.contains(", iar mesajul e pentru "); }

    /** "gpt-6.2-sol high", for the user. */
    String said() {
        return switch (action) {
            case SELECT -> model + (effort == null ? "" : " " + effort);
            case EFFORT -> "effort " + (effort != null ? effort : shift > 0 ? "mai mare" : "mai mic");
            case KEEP -> "același model";
            case AUTO -> "automat";
            case CONFIGURED -> "modelul tău" + (effort == null ? "" : " " + effort);
            case NONE -> "";
        };
    }

    /** One accepted mention of a model. */
    private record Named(String agent, String model, String effort, String problem) {}

    private static ModelRequest read(String text, String agent, boolean bare) {
        List<Named> named = new ArrayList<>();
        String hint = null, effort = null, open = null;
        Action action = Action.NONE;
        int shift = 0;
        StringBuilder rest = new StringBuilder();
        boolean first = true, reported = false;
        for (String clause : text.split("(?<=[!?;\\n])|(?<=\\.)(?=\\s|$)")) {
            if (clause.isBlank()) continue;
            boolean question = clause.strip().endsWith("?") && !POLITE.matcher(clause.strip()).find();
            boolean opening = first;
            first = false;
            String left = clause;
            int colon = clause.indexOf(':');
            // "documentația spune: folosește sol": what follows is told, not ordered.
            boolean told = reported || colon > 0 && REPORT.matcher(clause.substring(0, colon)).find();
            reported = clause.strip().endsWith(":") && REPORT.matcher(clause).find();
            if (!question && !told) {
                clause = SLASHED.matcher(clause).replaceAll("$1 or ");
                if (open == null) open = alternatives(clause);
                Matcher m = MODEL.matcher(clause);
                int from = 0;
                while (m.find(from)) {
                    from = m.end();
                    Matcher after = AFTER.matcher(clause.substring(m.end()));
                    String level = after.find() ? level(after.group("bare") != null ? after.group("bare") : after.group("said")) : null;
                    int end = m.end() + (level == null ? 0 : after.end());
                    Verdict v = ordered(clause, m, level, end, bare && opening);
                    if (v == Verdict.NO) continue;
                    if (v == Verdict.UNCLEAR) {
                        hint = "am văzut „" + clause.substring(m.start(), end).strip() + "”, dar nu e clar că e o comandă; scrie „continuă cu " + label(m) + "”";
                        continue;
                    }
                    if (level == null) level = effort(clause.substring(0, m.start()) + " " + clause.substring(end));
                    named.add(named(m, level));
                    left = left.replace(clause.substring(m.start(), end), " ");
                    from = Math.max(from, end);
                }
                String s = segment(clause, clause.length());
                boolean order = Pattern.compile("\\b" + ORDER + "\\b").matcher(clause).find(), no = NEGATED.matcher(s).find();
                Matcher mine = MINE.matcher(clause);
                // Judged by the words around it: "pe care l-am configurat" tells which model, not what happened.
                String around = mine.find() ? clause.substring(0, mine.start()) + "«»" + clause.substring(mine.end()) : null;
                if (named.isEmpty() && around != null && (order || RESTORED.matcher(clause).find()) && !NEGATED.matcher(segment(clause, mine.start())).find()
                    && !REPORT.matcher(around).find() && !ABOUT.matcher(around).find()) {
                    action = Action.CONFIGURED;
                    effort = effort(clause);
                    left = MINE.matcher(left).replaceAll(" ");
                } else if (named.isEmpty() && !no && !REPORT.matcher(clause).find()) {
                    if (AUTO.matcher(clause).find()) {
                        action = Action.AUTO;
                        left = AUTO.matcher(left).replaceAll(" ");
                    } else {
                        boolean think = THINK.matcher(clause).find(), bareEffort = clause.strip().matches("(?:cu\\s+|with\\s+)?(?:" + EFFORT.pattern().replace("?<a>", "").replace("?<b>", "") + ")[\\s.!]*");
                        if (think && (order || bareEffort) && !ABOUT.matcher(clause).find()) {
                            String e = effort(clause);
                            int by = e != null ? 0 : UP.matcher(clause).find() ? 1 : DOWN.matcher(clause).find() ? -1 : 0;
                            if (e != null || by != 0) {
                                Matcher two = LEVELS.matcher(clause);
                                if (e != null && two.find()) open = "mai multe niveluri de effort (" + two.group("one") + ", " + two.group("other") + ")";
                                action = Action.EFFORT;
                                effort = e;
                                shift = by;
                                left = EFFORT.matcher(left).replaceAll(" ");
                            }
                        } else if (think && order && effort(clause) != null) {
                            hint = "am văzut un nivel de reasoning, dar pare să fie despre proiect; pentru tine scrie „folosește reasoning high”";
                        }
                        if (SAME.matcher(clause).find() && (order || think)) {
                            if (action != Action.EFFORT) action = Action.KEEP;
                            left = SAME.matcher(left).replaceAll(" ");
                        }
                    }
                }
            }
            rest.append(left);
        }
        String other = rest.toString().replaceAll("\\s+", " ").strip();
        Scope scope = TURN.matcher(text).find() ? Scope.TURN : SESSION.matcher(text).find() ? Scope.SESSION : Scope.ASSIGNMENT;
        if (open != null) return none(null, "ai numit " + open + ": nu am ales niciunul; scrie „continuă cu …” cu unul singur", other);
        if (!named.isEmpty()) {
            List<Named> mine = named.stream().filter(n -> n.agent().equals(agent)).toList();
            if (mine.isEmpty()) {
                Named n = named.get(0);
                return none(n.model() + " e model " + (n.agent().equals("claude") ? "Claude" : "Codex")
                    + ", iar mesajul e pentru " + (agent.equals("claude") ? "Claude" : "Codex"), hint, other);
            }
            Set<String> models = new LinkedHashSet<>();
            for (Named n : mine) models.add(n.model());
            if (models.size() > 1)
                return none(null, "ai numit mai multe modele (" + String.join(", ", models) + "): nu am ales niciunul; scrie „continuă cu …” cu unul singur", other);
            Named n = mine.get(mine.size() - 1);
            if (n.problem() != null) return none(n.problem(), hint, other);
            return new ModelRequest(Action.SELECT, n.model(), n.effort(), 0, scope, null, hint, other);
        }
        if (action == Action.NONE) return none(null, hint, other);
        return new ModelRequest(action, null, effort, shift, scope, null, null, other);
    }

    private static final String OR = "(?:or|sau|ori|fie)";
    /** What stands between two models offered as alternatives; {@code strong}: it says so, a comma alone only lists. */
    private static final Pattern JOINED = Pattern.compile("\\s*,?\\s*(?:(?<strong>" + OR + ")\\b[\\s,]*(?:(?:perhaps|maybe|poate|eventual|even|chiar|else|with|using|cu|on|pe)\\b[\\s,]*)*)?"),
        SLASHED = Pattern.compile("(?<![\\w./-])(" + NAMES + ")\\s*/\\s*(?=(?:" + NAMES + ")(?![\\w/-]|\\.\\w))"),
        OTHER_LEVEL = Pattern.compile("^\\s*,?\\s*" + OR + "\\s+(?:" + LEVEL + ")\\b(?![- ]*(?:risk|risc|priorit|quality))"),
        LEVELS = Pattern.compile("\\b(?<one>" + NIVEL + ")\\s*,?\\s*" + OR + "\\s+(?<other>" + NIVEL + ")\\b");

    /** "Sonnet or Opus", ordered: what the user left open, for the hint; null when the clause orders no such thing. */
    private static String alternatives(String clause) {
        Matcher m = MODEL.matcher(clause);
        Set<String> group = new LinkedHashSet<>();
        boolean open = false, strong = false;
        int end = -1;
        for (int from = 0; m.find(from); ) {
            Matcher j = end < 0 ? null : JOINED.matcher(clause.substring(end, m.start()));
            if (j == null || !j.matches() || m.start() == end) {
                if (open && strong && group.size() > 1) break;
                group.clear();
                strong = false;
                // Whether the first of them is ordered, whatever is said after it.
                open = ordered(clause.substring(0, m.end()), m, null, m.end(), false) == Verdict.YES;
            } else strong |= j.group("strong") != null;
            group.add(named(m, null).model());
            Matcher after = AFTER.matcher(clause.substring(m.end()));
            end = m.end() + (after.find() ? after.end() : 0);
            if (open && end > m.end() && OTHER_LEVEL.matcher(clause.substring(end)).find())
                return "mai multe niveluri de effort pentru " + label(m);
            from = end;
        }
        return open && strong && group.size() > 1 ? "mai multe modele (" + String.join(", ", group) + ")" : null;
    }

    private enum Verdict { YES, NO, UNCLEAR }

    /** The part of the clause a name belongs to: after the last comma or conjunction before {@code at}. */
    private static String segment(String clause, int at) {
        String before = clause.substring(0, at);
        Matcher m = Pattern.compile(",|\\s(?:si|and|dar|but|ci|iar|apoi|then)\\s|:").matcher(before);
        int from = 0;
        while (m.find()) from = m.end();
        return before.substring(from);
    }

    private static Verdict ordered(String clause, Matcher m, String level, int end, boolean opening) {
        String before = clause.substring(0, m.start()), near = segment(clause, m.start()), after = clause.substring(end);
        String name = m.group("name") != null ? m.group("name") : m.group("gname");
        boolean word = WORDS.contains(name == null ? "" : name) && m.group("gver") == null && level == null && !m.group().contains("model") && !m.group().contains("gpt");
        if (NEGATED.matcher(near).find() || FROM.matcher(before).find()) return Verdict.NO;
        if (REPORT.matcher(clause).find()) return Verdict.NO;
        Matcher o = ORDERED.matcher(before);
        boolean order = false, close = false;
        int at = 0;
        while (o.find(at)) {   // the last order word before the name
            String lead = before.substring(0, o.start());
            order = LEAD.matcher(segment(before, o.start()).strip()).matches() || lead.isBlank() || o.group().matches("(?:using|folosind|utilizand).*");
            close = BETWEEN.matcher(o.group("between").replaceAll("[,]", " ")).matches();
            at = o.start() + 1;
            if (order && close) break;
        }
        boolean with = WITH.matcher(before).find() || m.group().startsWith("model") && WITH.matcher(before + " ").find();
        boolean whole = opening && LEAD.matcher(before.strip()).matches() && after.strip().matches("(?:[,.!;)]|te rog|please|[\\s])*");
        if (order && close && ABOUT.matcher(after).find()) return Verdict.UNCLEAR;
        if (word) {
            boolean ends = after.matches("(?s)\\s*(?:[,.!;)\\n]|$|(?:te rog|please|pentru (?:toat|intreag|lucrar|acest|asta|tot)|for (?:the|this|all)|doar|numai|just|only|acum|now|de acum|mereu|from now|pana|until|in continuare|mai departe|si (?:cu |pe )?(?:reasoning|effort|efort|continua)|cu (?:reasoning|effort|efort)|with )).*");
            return order && close && ends ? Verdict.YES : order && close && name.equals("sol") ? Verdict.UNCLEAR : Verdict.NO;
        }
        if (whole || order && close) return Verdict.YES;
        // "repară bugul cu opus": any order may say with what.
        if (with && !ABOUT.matcher(clause).find()) return Verdict.YES;
        return with ? Verdict.UNCLEAR : Verdict.NO;
    }

    private static String label(Matcher m) {
        return m.group("name") != null ? m.group("name") : m.group("gname") != null ? m.group("gname") : m.group().strip();
    }

    /** The catalog's model for a name; {@code problem}: there is none. */
    private static Named named(Matcher m, String effort) {
        if (m.group("claude") != null) return new Named("claude", m.group("claude"), effort, null);
        if (m.group("gpt") != null) return new Named("codex", m.group("gpt"), effort, unknown(m.group("gpt"), "codex"));
        String name = m.group("gname") != null ? m.group("gname") : m.group("name");
        if (CLAUDE.contains(name)) {
            // Claude Code takes the family's name for its latest model, or a full id.
            String version = m.group("ver");
            return new Named("claude", version == null ? name : "claude-" + name + "-" + version.replace('.', '-'), effort, null);
        }
        String id = Router.codex().models().keySet().stream().filter(k -> k.endsWith("-" + name)).findFirst().orElse(null);
        String version = m.group("gver") != null ? m.group("gver") : m.group("ver");
        if (id == null || version != null && !id.equals("gpt-" + version + "-" + name))
            return new Named("codex", "gpt-" + version + "-" + name, effort, unknown("gpt-" + version + "-" + name, "codex"));
        return new Named("codex", id, effort, null);
    }

    private static String unknown(String model, String agent) {
        return model + " nu e în catalogul " + (agent.equals("claude") ? "Claude" : "Codex") + ". Poți cere: "
            + String.join(", ", new java.util.TreeSet<>(Router.catalog(agent).models().keySet()));
    }

    /** The effort said in the clause next to "reasoning", or null. */
    private static String effort(String clause) {
        Matcher m = EFFORT.matcher(clause);
        String last = null;
        // "de la medium la high": the last one is where it goes.
        while (m.find()) last = m.group("a") != null ? m.group("a") : m.group("b");
        Matcher to = Pattern.compile("\\b(?:la|to|pe)\\s+(?<z>" + NIVEL + ")\\b").matcher(clause);
        if (THINK.matcher(clause).find()) while (to.find()) last = to.group("z");
        return last == null ? null : level(last);
    }

    static String level(String word) {
        return switch (word) {
            case "low", "mic", "scazut", "redus" -> "low";
            case "medium", "mediu" -> "medium";
            case "high", "mare", "ridicat", "inalt" -> "high";
            case "xhigh", "x-high", "extra high", "very high", "foarte mare", "foarte ridicat" -> "xhigh";
            case "ultra" -> "ultra";
            default -> word.startsWith("min") ? "low" : "max";
        };
    }

    // ---- what the user says, without what they quote ----

    private static final Pattern JUST_MODEL = Pattern.compile("(?i)\\s*(?:gpt[- ]?[\\d.]+[- ]?)?(?:claude-)?(?:" + NAMES + ")?[\\d.-]*(?:\\s+(?:" + LEVEL + "))?\\s*");

    /** Lower case without diacritics; code, quotes, pasted blocks, log lines and tables left out (a quoted model name alone stays). */
    static String spoken(String message) {
        String t = message.replaceAll("(?s)```.*?(?:```|$)", "\n").replaceAll("(?s)<(pasted_content|log|code|pre|quote)\\b[^>]*>.*?</\\1>", "\n");
        t = unquote(unquote(unquote(unquote(t, "`([^`\\n]*)`"), "„([^”\"\\n]*)[”\"]"), "“([^”\\n]*)”"), "\"([^\"\\n]*)\"");
        t = unquote(t, "«([^»\\n]*)»");
        StringBuilder out = new StringBuilder();
        for (String line : t.split("\n"))
            if (!line.matches("\\s*(?:>|\\||\\$ |\\[\\w+]|\\d{4}-\\d\\d-\\d\\d[ T]|\\d\\d:\\d\\d|(?:INFO|WARN|ERROR|DEBUG|router)\\b\\s*:?).*")) out.append(line).append('\n');
        return Router.plain(out.toString());
    }

    private static String unquote(String t, String pattern) {
        return Pattern.compile(pattern).matcher(t).replaceAll(r -> Matcher.quoteReplacement(
            !r.group(1).isBlank() && JUST_MODEL.matcher(r.group(1)).matches() ? " " + r.group(1).strip() + " " : " «» "));
    }

    // ---- against what the provider has ----

    private static final List<String> EFFORTS = List.of("low", "medium", "high", "xhigh", "max", "ultra");

    /** The efforts of a model, null for one that is not known. */
    static Set<String> efforts(String agent, String model) {
        Map<String, Set<String>> models = Router.catalog(agent).models();
        if (models.containsKey(model)) return models.get(model);
        for (var e : models.entrySet())   // a full Claude id, "opus[1m]"
            if (agent.equals("claude") && model.matches("(?:claude-)?" + e.getKey() + "(?:-\\d+)*(?:\\[1m])?")) return e.getValue();
        return null;
    }

    /** What the turn is told to run on: {@code chosen} before (or null), {@code now} running, {@code own} configured; null: the user's own model. */
    Router.Step from(String agent, Router.Step chosen, Router.Step now, Router.Step own) {
        return switch (action) {
            case SELECT -> on(agent, chosen != null ? chosen : own);
            case EFFORT, KEEP -> on(agent, chosen != null ? chosen : now);
            case CONFIGURED -> effort == null ? null : on(agent, own);
            default -> null;
        };
    }

    /** The step this order means, from what runs now ({@code base}); throws with the reason (Romanian) when the provider has none. */
    Router.Step on(String agent, Router.Step base) {
        String model = action == Action.SELECT ? this.model : base.model();
        String effort = this.effort != null ? this.effort : base.effort();
        Set<String> has = efforts(agent, model);
        if (shift != 0) {
            int to = EFFORTS.indexOf(effort) + shift;
            if (to < 0 || to >= EFFORTS.size() || has != null && !has.contains(EFFORTS.get(to)))
                throw new IllegalArgumentException(model + " e deja la effort " + effort + ", nu are unul " + (shift > 0 ? "mai mare" : "mai mic"));
            effort = EFFORTS.get(to);
        }
        if (has != null && !has.contains(effort))
            throw new IllegalArgumentException(model + " nu are effort " + effort + ". Are: "
                + String.join(", ", EFFORTS.stream().filter(has::contains).toList()));
        return new Router.Step(model, effort, false, false);
    }
}
