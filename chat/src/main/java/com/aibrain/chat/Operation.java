package com.aibrain.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What reaches outside the files of the project. AIBRAIN goes on with one of these by itself only when the user's own
 * message ordered it in this piece of work, for the same target: what is left has to name what the order names, no more
 * and no less. In doubt it is not covered: a word this class does not know can only stop the work, never let it go on.
 * It gives no permission: the CLI's own and the system's stay as they are.
 */
enum Operation {
    INSTALL("(?:re)?install\\w*|(?:re)?instal[aeiu]\\w*|set(?:ting)? up|setup", "upgrad\\w*", "configur\\w+ (?:the )?(?:system|machine|sistem\\w*)", "uninstall\\w*|dezinstal\\w*"),
    DEPLOY("(?:re)?deploy\\w*|lans\\w*|roll(?:ing|ed)? ?out\\w*|go(?:ing)? live|ship(?:ping)?\\b", "publish\\w*|publica\\w*|public\\b(?! (?:api|method|class|interface|function))|releas\\w*"),
    PUSH("(?:git )?push\\w*", "^(?:the |a |un )?merge\\b|merge (?:the|it|into|to|in|branch\\w*|prs?|pull|ramur\\w*|main|master|requests?|commit\\w*)\\b|(?:the|a|un|fa|do) merge\\b|merge-ul|merging|integrarea in main", "tag(?:ging)? (?:the|a) release"),
    DELETE("(?:delet|remov|eras|purg|truncat|sterg|elimin|golir)\\w*|wip(?:e|ing)\\b|drop\\w*|golest\\w*|golesc",
        // Of data only: the same said of code is work in its files.
        "(?:clean|clear|curat|reset|overwrit|suprascri|restor|restaur|prun|format)\\w*(?: up| out| off)?(?=(?: \\S+){0,3}? (?:databases?|db|baz[a-z]*|data|datele|tables?|tabel\\w*|records?|inregistr\\w*|backups?|copi[a-z]*|disks?|drives?|disc\\w*|partiti\\w*|folders?|folder\\w*|director\\w*|volum\\w*|buckets?|storage|logs?|jurnal\\w*|servers?|server\\w*|environments?|medi\\w*|accounts?|cont(?:ul|uri|urile)?|vms?|production)\\b)"),
    MIGRATE("migrat\\w*|migr(?:ez|ea|are)\\w*"),
    RUNNING_SYSTEM("restart\\w*|reboot\\w*|reporn\\w*", "servici\\w* (?:de )?sistem|systemctl"),
    SEND("send\\w*|trimit\\w*|e-?mail\\w*|notify (?:the )?(?:users?|customers?|clients?)"),
    PAY("pay\\w*|purchas\\w*|buy(?:ing)?\\b|cumpar\\w*|plat(?:a|esc|i|ire|este|esti)\\b"),
    ELEVATE("sudo|elevat\\w*|as root|ca root", "permission\\w*|permisiun\\w*", "credential\\w*|secrets?\\b|parol\\w*|passwords?"),
    /** Not an operation by its verb: where the work would be done. */
    PLACE("vms?\\b|production\\b");

    private final Pattern[] kinds;

    Operation(String... kinds) {
        this.kinds = new Pattern[kinds.length];
        for (int i = 0; i < kinds.length; i++) this.kinds[i] = Pattern.compile("(?<![\\w-])(?:" + kinds[i] + ")(?:-?(?:ul|ului|uri|urile)\\b)?");
    }

    // ---- a clause: the operation and what it is on ----

    /** {@code lead}: what stands before the operation; {@code target}: every word that says on what, where and within what limits. */
    private record Phrase(Operation of, int kind, String lead, String word, Set<String> target) {
        boolean same(Phrase o) { return of == o.of && kind == o.kind && target.equals(o.target); }
    }

    /** Between the parts of a sentence; not inside a name, a path or a version. */
    private static final Pattern CLAUSE = Pattern.compile("[,:;](?=\\s|$)|[.!?](?=\\s|$)|\\n|(?<=\\s)(?:and|then|but|or|si|și|şi|apoi|iar|dar|ci|sau|nici|instead)(?=\\s)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** The same thing under the names both languages give it. Only what is surely one thing: two that merge would let one stand for the other. */
    private static final String[][] NAMES = {
        {"vms", "virtual machines|masini(?:le|lor)? virtuale(?:le|lor)?|vms\\b|vm-?uri(?:le|lor)?\\b"}, {"vm", "virtual machine|masin[a-z]* virtual[a-z]*|(?:vm|mv)(?:-?(?:ul|ului))?\\b"},
        {"host", "(?:this|my|the local|local) (?:computer|machine|pc|laptop)|(?:calculator|laptop|pc)(?:-?(?:ul|ului))?(?: (?:meu|asta|acesta|local|gazda))?\\b|masin[a-z]* (?:gazda|locala|mea)|host(?:-?ul(?:ui)?)?\\b|gazd[a-z]*"},
        {"databases", "databases|bazel(?:e|or) de date"}, {"database", "baz[a-z]* de date|database|db\\b"}, {"production", "producti[a-z]*|prod\\b"}, {"apps", "applications|apps|aplicatii(?:le|lor)?\\b"}, {"app", "aplicati[a-z]*|application|app\\b"},
    };
    private static final Pattern[] NAME = new Pattern[NAMES.length];
    /** Whole words only, so a name that merely begins like one ("server2") stays itself; one and several are not the same. */
    private static final String ONE = "(?:ul|ului)?", MANY = "(?:s|e|ele|elor|uri|urile|urilor|i|ii|ilor)";
    private static final String[][] WORDS = {
        {"test", "test" + ONE + "|test" + MANY + "|testing|testarea?"}, {"data", "dat[ae]|datel(?:e|or)"}, {"database", "baz(?:a|ei)"}, {"versions", "versions|versiuni(?:le|lor)"}, {"version", "version|versiun(?:e|ea|ii)"}, {"packages", "packages|pachet(?:e|ele|elor)"}, {"package", "package|pachet" + ONE},
        {"repos", "repos|repositories|repository-?urile"}, {"repo", "repo(?:ul|ului)?|repository|repositor(?:iul|iului)|depozit" + ONE}, {"branches", "branches|ramuri(?:le|lor)?"}, {"branch", "branch" + ONE + "|ramur(?:a|ii)"}, {"servers", "server" + MANY}, {"server", "server" + ONE},
        {"services", "services|servicii(?:le|lor)"}, {"service", "service|servici(?:u|ul|ului)"}, {"backups", "backup" + MANY + "|copii(?:le|lor)?"}, {"backup", "backup" + ONE + "|copi(?:e|a|ei)"}, {"old", "vech(?:e|i|ile|ilor|iul)"}, {"new", "nou[al]?|noi|noile|noua"},
        {"all", "tot|toat[ae]|toti|every|everything|totul|tuturor"}, {"users", "users|utilizatori(?:i|lor)?"}, {"user", "user|utilizator" + ONE}, {"clients", "customers|clients|clienti(?:i|lor)?"}, {"client", "client" + ONE + "|customer"}, {"messages", "messages|mesaj(?:e|ele|elor)"}, {"message", "message|mesaj" + ONE},
        {"invoices", "invoices|facturi(?:le|lor)"}, {"invoice", "invoice|factur(?:a|ii)"}, {"files", "files|fisier(?:e|ele|elor)"}, {"file", "file|fisier" + ONE}, {"folders", "folder" + MANY + "|directories|directoare(?:le|lor)?"}, {"folder", "folder" + ONE + "|director(?:y|ul|ului)?"},
        {"reports", "reports|rapoart(?:e|ele|elor)"}, {"report", "report|raport" + ONE}, {"temporary", "temp|temporar[aei]?"}, {"scripts", "script" + MANY}, {"script", "script" + ONE}, {"checks", "checks|verificari(?:le|lor)?"}, {"check", "check|verificar(?:e|ea|ii)"},
    };
    private static final Pattern[] WORD = new Pattern[WORDS.length];

    static {
        for (int i = 0; i < NAMES.length; i++) NAME[i] = Pattern.compile("(?<![\\w./@-])(?:" + NAMES[i][1] + ")(?![\\w./@-])");
        for (int i = 0; i < WORDS.length; i++) WORD[i] = Pattern.compile(WORDS[i][1]);
    }

    /** Words that name no target, wherever they stand; before the operation also those that only lead to it. */
    private static final Pattern LITTLE = Pattern.compile("a|an|the|al|ale|ai|o|un|unei|unui|lui|of|de|it|its|this|that|asta|step|pas|pasul|mea|meu|mele|mei|ta|tau|tale|my|our|your|me|mi|imi|please"),
        LEAD = Pattern.compile("@?(?:claude|codex)|te|va|rog|sa|kindly|also|now|acum|ok|okay|da|yes|vreau|doresc|we|i|want|need|you|should|must|trebuie|can|may|poti|puteti|go|ahead|just|doar|numai|only|finally|final|sfarsit|apoi|then|next|urmeaza|ramane|raman|ramas|ramasa|mai|e|este|is|be|what|ce|remains|remaining|left|still|inca"
            + "|shall|could|would|like|do|permisiunea|acordul|aprobarea|approval|permission|have|\\d+[.)]"),
        /** Said to be done: with one of these the operation may be named instead of ordered ("fă deploy", "approve the installation of ..."). */
        DOES = Pattern.compile("fa|faci|faceti|do|make|run|rulez|ruleaza|rulezi|rularea|running|execut[a-z]*|efectu[a-z]*|perform[a-z]*|continu[a-z]*|proceed|treci|aprob|approve|autorizez|autoriza[a-z]*|authori[sz]e|permit|allow|start|incepe|porneste|termin[a-z]*|finaliz[a-z]*|finish|complete|acordul|aprobarea|approval|permission|foloseste|folosesti|use"),
        FROM = Pattern.compile("from|din|dinspre|dintre"), TO = Pattern.compile("in|into|onto|on|pe|to|la|at|catre|spre"), FOR = Pattern.compile("for|pentru|cu|with");

    private static final Pattern SPLIT = Pattern.compile("[\\s,()\\[\\]{}\"'“”„«»*]+");

    /** The operation a clause names first, with its target; null when it names none. */
    private static Phrase phrase(String clause) {
        String c = Router.plain(clause).replace("`", "");
        for (int i = 0; i < NAMES.length; i++) c = NAME[i].matcher(c).replaceAll(NAMES[i][0]);
        c = c.strip();
        Operation of = null;
        int kind = 0, from = c.length(), to = 0;
        for (Operation o : values()) for (int k = 0; k < o.kinds.length; k++) {
            Matcher m = o.kinds[k].matcher(c);
            // A place only when nothing is done there by name.
            if (o == PLACE ? of == null && m.find() : find(m, o, c) && (m.start() < from)) {
                of = o;
                kind = k;
                from = m.start();
                to = m.end();
            }
        }
        if (of == null) return null;
        String lead = c.substring(0, from).strip(), word = c.substring(from, to);
        Set<String> target = new TreeSet<>();
        if (of == PLACE) target.add(word);
        // From one place to another is not the other way round.
        String way = "";
        for (String part : new String[]{lead, c.substring(to)}) {
            for (String w : SPLIT.split(part)) {
                w = w.replaceAll("^[.;:!?-]+|[.;:!?-]+$", "");
                if (w.isEmpty()) continue;
                if (FROM.matcher(w).matches()) way = "<";
                else if (TO.matcher(w).matches()) way = ">";
                else if (FOR.matcher(w).matches()) way = "";
                else if (!LITTLE.matcher(w).matches() && !(part == lead && (LEAD.matcher(w).matches() || DOES.matcher(w).matches()))) target.add(way + name(w));
            }
            way = "";
        }
        return new Phrase(of, kind, lead, word, target);
    }

    private static boolean find(Matcher m, Operation o, String c) {
        while (m.find()) if (o != DELETE || !CODE.matcher(c.substring(m.end())).lookingAt() || THINGS.matcher(c.substring(m.end())).find()) return true;
        return false;
    }

    private static String name(String w) {
        w = w.replaceAll("(?<=\\w)-(?:ul|ului|uri|urile|urilor)$", "");
        for (int i = 0; i < WORDS.length; i++) if (WORD[i].matcher(w).matches()) return WORDS[i][0];
        return w.matches("[a-z]+") ? w.replaceAll("(?<=[a-z]{4})(?:ului|urile|urilor|ilor|elor|ul)$", "") : w;
    }

    // ---- what the agent says is left ----

    /** Taken out of the code is work in its files; data, a server or a branch is not. */
    private static final Pattern CODE = Pattern.compile("(?: \\S+){0,3}? (?:code|cod\\w*|imports?|import\\w*|functions?|functi\\w*|methods?|metod\\w*|class\\w*|clas\\w*|tests?|test\\w*|comments?|coment\\w*|lines?|lini\\w*|duplic\\w*|warnings?|usages?|references?|field\\w*|variabl\\w*|param\\w*)\\b"),
        THINGS = Pattern.compile("\\b(?:data|date|datel\\w*|db|database\\w*|baz\\w*|tables?|tabel\\w*|records?|inregistr\\w*|backup\\w*|copii\\w*|users?|utilizator\\w*|accounts?|cont\\w*|server\\w*|vm|production|producti\\w*|environment\\w*|mediu\\w*|branch\\w*|ramur\\w*|buckets?|volum\\w*)\\b"),
        /** Written about, or a part of the program: "the tests for the installer", "fix the password form". */
        EDIT = Pattern.compile("^(?:the |a )?(?:fix\\w*|repar\\w*|corect\\w*|refactor\\w*|writ(?:e|ing)|scri[ue]\\w*|document\\w*|implement\\w*|review\\w*|(?:(?:unit|more|write|scriu) )*(?:tests?|test(?:e|ele|ul))(?= (?:for|pentru|of|de)\\b)|docs?\\b)"),
        PART = Pattern.compile("\\b(?:tests?|test(?:e|ele|ul)|docs?|documentati\\w*|document\\w*|scripts?|script-?ul|code|cod\\w*|forms?|formular\\w*|pages?|pagin\\w*|screens?|ecran\\w*|dialog\\w*|buttons?|buton\\w*|modul\\w*|functions?|functi\\w*|class\\w*|clas\\w*|parser\\w*|handler\\w*|components?|component\\w*|validat\\w*|valid[aă]\\w*|notes)\\b"),
        PLACES = Pattern.compile("\\b(?:production|vms?|host|servers?)\\b"), ACTS = Pattern.compile("\\b(?:run|runs|running|rul\\w+|execut\\w*|apply|appl\\w+|aplic|aplica|lans\\w*|porn\\w*|against)\\b"), PREPOSED = Pattern.compile("^(?:in|into|on|onto|to|at|from|pe|la|din|catre|pentru|for|with|cu)\\b"),
        /** Of a prohibition: "nothing", "any". */
        NONE = Pattern.compile("\\b(?:mai|face|faca|faceti|facem|anything|nothing|nimic|orice|any|nicio|niciun)\\b");

    /** Taking something out of the code. */
    static boolean inCode(String plain) {
        Matcher m = DELETE.kinds[0].matcher(plain);
        return m.find() && CODE.matcher(plain.substring(m.end())).lookingAt() && !THINGS.matcher(plain.substring(m.end())).find();
    }

    /** What the text would do outside the project's files that no order covers, in its own words. */
    static List<String> uncovered(String left, List<String> orders) {
        List<String> out = new ArrayList<>();
        if (left == null) return out;
        boolean acts = ACTS.matcher(Router.plain(left)).find();
        for (String c : reaching(left)) if (!edits(c, acts) && !covered(c, orders)) out.add(c);
        return out;
    }

    /** Written about, or a part of the program, though it names an operation. */
    private static boolean edits(String c, boolean acts) {
        String plain = Router.plain(c);
        return !acts && EDIT.matcher(plain).find() && PART.matcher(plain).find() && !PLACES.matcher(String.join(" ", phrase(c).target())).find();
    }

    private static boolean covered(String c, List<String> orders) {
        Phrase p = phrase(c);
        return orders.stream().map(Operation::phrase).anyMatch(o -> o != null && o.same(p));
    }

    /** The clauses that {@link #uncovered} does not judge: they name no operation, or only write about one. */
    static List<String> others(String left, List<String> orders) {
        List<String> out = new ArrayList<>(), group = new ArrayList<>();
        boolean acts = ACTS.matcher(Router.plain(left)).find();
        for (String c : CLAUSE.split(left)) {
            if ((c = c.strip()).isEmpty()) continue;
            boolean names = phrase(c) != null;
            if (!names && (group.isEmpty() || !follows(Router.plain(c)))) {
                out.add(c);
                continue;
            }
            if (names) {
                settle(group, acts, orders, out);
                group.clear();
            }
            group.add(c);
        }
        settle(group, acts, orders, out);
        return out;
    }

    private static void settle(List<String> group, boolean acts, List<String> orders, List<String> out) {
        String whole = String.join(" ", group);
        if (!group.isEmpty() && edits(whole, acts) && !covered(whole, orders)) out.addAll(group);
    }

    /** Beside an operation: more of the same, unless it is plainly other work. */
    private static boolean follows(String plain) { return PREPOSED.matcher(plain).find() || !TurnOutcome.ownWork(plain); }

    /** The clauses that name an operation, each with what follows and is not plainly other work: it may widen it. */
    private static List<String> reaching(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder open = null;
        for (String c : CLAUSE.split(text)) {
            if ((c = c.strip()).isEmpty()) continue;
            String plain = Router.plain(c);
            if (phrase(c) != null) {
                if (open != null) out.add(open.toString());
                open = new StringBuilder(c);
            } else if (open != null && follows(plain)) open.append(' ').append(c);
        }
        if (open != null) out.add(open.toString());
        return out;
    }

    // ---- what the user orders ----

    /** Quoted, code or somebody else's words: named, not ordered. A single name between quotes is only a name. */
    private static final Pattern QUOTED = Pattern.compile("(?s)`{3}.*?(?:`{3}|$)|(?m:^\\s*>.*$)|`[^`\\n]*\\s[^`\\n]*`|\"[^\"\\n]*\\s[^\"\\n]*\"|\\u201e[^\\u201d\\n]*\\s[^\\u201d\\n]*\\u201d|\\u201c[^\\u201d\\n]*\\s[^\\u201d\\n]*\\u201d|\\u00ab[^\\u00bb\\n]*\\s[^\\u00bb\\n]*\\u00bb");
    private static final Pattern BULLET = Pattern.compile("^\\s*(?:[-*•]|\\d+[.)])\\s+"), SENTENCE = Pattern.compile("(?<=[.;!?])\\s+"),
        NEGATION = Pattern.compile("\\b(?:nu|n-|not|no|never|niciodata|nici|fara|without|don't|dont|doesn't|won't|evita|avoid|except|exceptia|interzis\\w*|forbidden|prohibited|anuleaza|cancel|opreste|stop|renunta|skip|lasa)\\b"),
        RESTRICTS = Pattern.compile("\\b(?:restrict\\w*|constrain\\w*|limit\\w*|exclu\\w*|interzi\\w*|out of scope|in afara domeniului)\\b"),
        /** What it hangs on cannot be checked here. */
        CONDITION = Pattern.compile("\\b(?:daca|if|when|cand|once|unless|after|dupa|before|inainte|until|pana|abia|provided|conditi\\w*|in caz|odata ce|imediat ce|as soon as|poate|eventual|maybe|perhaps|probabil|probably|while|cat timp)\\b"),
        AFTER_THAT = Pattern.compile("\\b(?:dupa (?:aceea|asta|care)|after (?:that|this)|pana la (?:capat|final)|inainte de toate)\\b"),
        ASKS_FIRST = Pattern.compile("\\b(?:intreab\\w*(?:-ma)?|cere(?:-mi|ti-mi)|ask (?:me|first)|check with me|confirm with me|wait for (?:my|me)|astept\\w* (?:\\w+ )?(?:acord\\w*|aprob\\w*|confirm\\w*|ok\\w*)|aprob eu|(?:iti|o sa) (?:zic|spun)|confirmarea mea|acordul meu|aprobarea mea|my (?:approval|ok|okay|confirmation|go-ahead|permission|consent))\\b"),
        GIVES = Pattern.compile("\\b(?:(?:ai|aveti) (?:acordul|aprobarea|permisiunea)(?: mea| meu)?|(?:you have|you've got) my (?:approval|ok|okay|permission|consent|go-ahead)|(?:fara sa ma (?:mai )?intreb\\w*|nu ma (?:mai )?intreb\\w*|without asking(?: me)?|(?:do not|don't) ask(?: me)?))\\b"),
        ON_SECOND_THOUGHT = Pattern.compile("^(?:dar|insa|but|wait|asteapta|nu|not|do not|don't|hold)\\b"), ONLY = Pattern.compile("^(?:dar |but )?(?:doar|numai|only|just)\\b"), EVERYTHING = Pattern.compile("\\b(?:nimic|nothing|anything|extern\\w*|outside|in afara)\\b"),
        CARRIES_ON = Pattern.compile("(?i)but|dar|ci|iar|instead|;"), DIRECTIVE = Pattern.compile("\\b(?:fa|faci|do|pasi\\w*|steps?|urmatoarele|following|todo|de facut|te rog|please|vreau|cerinte\\w*|taskuri\\w*|tasks?)\\b|^@?(?:claude|codex)$"),
        /** An order's own form of the verb. The name of the operation counts only with {@link #DOES}. */
        ORDERS = Pattern.compile("(?:re)?install|set up|upgrade|uninstall|(?:re)?instalez[ie]|(?:re)?instaleaza|(?:re)?instalati|dezinstaleaza|dezinstalezi|(?:re)?deploy|roll out|go live|ship|lanseaza|lansezi|publish|release|publica|publici|publicati|(?:git )?push|merge(?: (?:the|it|into|to|in|branch\\w*|prs?|pull|ramur\\w*|main|master|requests?|commit\\w*))?|delete|remove|erase|wipe|drop|purge|truncate|sterge|stergi|stergeti|elimina|elimini"
            + "|goleste|golesti|migrate|restart|reboot|reporneste|repornesti|restarteaza|send|e-?mail|notify (?:the )?(?:users?|customers?|clients?)|trimite|trimiti|trimiteti|pay|purchase|buy|cumpara|cumperi|plateste|platesti"),
        ARTICLE = Pattern.compile("(?:^|.* )(?:the|a|an|un|o)");

    /**
     * What a message of the user changes in what they {@code ordered} for this work. {@code gives} false: it is beside the
     * work, so it can only take back. A question, a quotation, a condition or a doubt orders nothing; a prohibition, or a
     * wish to be asked first, takes back what was ordered before.
     */
    static void hear(List<String> ordered, String message, String agent, boolean gives) {
        String heading = null;
        for (String line : QUOTED.matcher(message).replaceAll(" (citat) ").split("\\R")) {
            boolean bullet = BULLET.matcher(line).find();
            line = BULLET.matcher(line).replaceFirst("").strip();
            if (line.isEmpty()) continue;
            if (line.startsWith("#") || line.endsWith(":")) {
                heading = Router.plain(line).replaceAll("[#:]+", " ").strip();
                continue;
            }
            boolean forbids = heading != null && (NEGATION.matcher(heading).find() || RESTRICTS.matcher(heading).find());
            boolean directs = heading == null || !bullet || DIRECTIVE.matcher(heading).find();
            for (String s : SENTENCE.split(line)) sentence(ordered, s, agent, gives && directs, forbids);
        }
    }

    private static void sentence(List<String> ordered, String s, String agent, boolean gives, boolean forbids) {
        String plain = GIVES.matcher(AFTER_THAT.matcher(Router.plain(s)).replaceAll(" ")).replaceAll(" ");
        if (ASKS_FIRST.matcher(plain).find()) {
            ordered.clear();
            return;
        }
        if (plain.endsWith("?")) return;
        boolean conditional = CONDITION.matcher(plain).find(), not = forbids, any = false;
        List<String> now = new ArrayList<>();
        Phrase banned = null;
        Matcher cut = CLAUSE.matcher(s);
        for (int at = 0, to; at <= s.length(); at = to) {
            boolean last = !cut.find();
            String c = s.substring(at, last ? s.length() : cut.start()).strip(), by = last ? "" : cut.group();
            to = last ? s.length() + 1 : cut.end();
            if (c.isEmpty()) continue;
            String p = Router.plain(c);
            boolean negated = NEGATION.matcher(GIVES.matcher(p).replaceAll(" ")).find();
            String wanted = NONE.matcher(NEGATION.matcher(p).replaceAll(" ")).replaceAll(" ");
            Phrase of = phrase(c);
            if (of != null) {
                any = true;
                banned = negated || not || conditional ? of : null;
                if (banned != null) takeBack(ordered, now, phrase(wanted));
                else if (gives && orders(of, agent)) now.add(c);
            } else if (banned != null && (negated || not) && !TurnOutcome.ownWork(p)) takeBack(ordered, now, phrase(banned.word() + " " + wanted));      // "nici pe ..."
            else if (!now.isEmpty() && PREPOSED.matcher(p).find() && !negated) now.set(now.size() - 1, now.get(now.size() - 1) + " " + c);
            else if (negated && !now.isEmpty() && !TurnOutcome.ownWork(p) && !placed(p, now)) now.clear();      // a limit nobody can check
            else if (!now.isEmpty() && ONLY.matcher(p).find() && !TurnOutcome.ownWork(p) && !phrase(now.get(now.size() - 1)).target().containsAll(words(p))) now.clear();
            // "Do not merge, install or push": what follows is not wanted either, until something else is said.
            not = forbids || (not || negated) && !CARRIES_ON.matcher(by).matches();
            // "For example: install ..." is told, not asked.
            if (by.equals(":") && !DIRECTIVE.matcher(p).find()) gives = false;
        }
        if (!any && (NEGATION.matcher(plain).find() && EVERYTHING.matcher(plain).find() || conditional && ON_SECOND_THOUGHT.matcher(plain).find())) ordered.clear();
        if (!any && ONLY.matcher(plain).find() && !ordered.isEmpty()) ordered.removeIf(o -> !phrase(o).target().containsAll(words(plain)));
        for (String c : now) if (!ordered.contains(c)) ordered.add(c);
    }

    /** "Nu pe host" beside "în VM": the order already says where. */
    private static boolean placed(String negated, List<String> now) {
        String rest = negated.replaceFirst("^(?:nu|not)\\s+", "");
        return PREPOSED.matcher(rest).find() && Pattern.compile("\\b(?:in|into|on|onto|to|pe|la)\\b").matcher(Router.plain(now.get(now.size() - 1))).find();
    }

    private static Set<String> words(String plain) {
        Phrase p = phrase("install " + ONLY.matcher(plain).replaceFirst(""));
        return p.target();
    }

    /**
     * A prohibition ends every order of its kind, unless it surely names something else: "nu instala pe host" leaves the
     * one for the virtual machine. A word that is not known here does not save the order.
     */
    private static void takeBack(List<String> ordered, List<String> now, Phrase not) {
        for (List<String> l : List.of(ordered, now)) l.removeIf(o -> {
            Phrase p = phrase(o);
            Set<String> mine = bare(p);
            return p.of() == not.of() && bare(not).stream().noneMatch(w -> !mine.contains(w) && (KNOWN.contains(w) || !w.matches("[a-z]+")));
        });
    }

    /** The target without the way and the number. */
    private static Set<String> bare(Phrase p) {
        Set<String> out = new TreeSet<>();
        for (String w : p.target()) out.add(w.replaceAll("^[<>]|(?<=[a-z]{2})s$", ""));
        return out;
    }

    private static final Set<String> KNOWN = new TreeSet<>();

    static {
        for (String[][] names : List.of(NAMES, WORDS)) for (String[] n : names) KNOWN.add(n[0]);
    }

    /** The clause tells this agent to do it: the verb in the form of an order and nothing before it but what leads to it. */
    private static boolean orders(Phrase p, String agent) {
        boolean does = false;
        for (String w : p.lead().isEmpty() ? new String[0] : SPLIT.split(p.lead())) {
            w = w.replaceAll("[.;:!?-]+$", "");
            if (w.replace("@", "").matches("claude|codex") && !w.endsWith(agent)) return false;
            does |= DOES.matcher(w).matches();
            if (p.of() != PLACE && p.of() != ELEVATE && !w.isEmpty() && !LEAD.matcher(w).matches() && !DOES.matcher(w).matches() && !LITTLE.matcher(w).matches()) return false;
        }
        if (p.of() == PLACE || p.of() == ELEVATE && p.kind() == 0) return p.lead().matches("(?:(?:" + LEAD.pattern() + "|si) )*(?:run|ruleaza|rulezi|test|testeaza|testezi|try|incearca|verifica|verifici|check|start|porneste|foloseste|use|creeaza|create|executa)\\b.*");
        return ORDERS.matcher(p.word()).matches() && !ARTICLE.matcher(p.lead()).matches() || does;
    }
}
