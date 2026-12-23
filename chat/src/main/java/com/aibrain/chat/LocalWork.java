package com.aibrain.chat;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Whether what is left is surely work in the project's own files. It is a rule about what is recognised, not a list of what is
 * dangerous: a part passes when it begins with an activity known here, says it of something a project is made of, and brings no
 * other action along. Everything else, also what is harmless in words not known here, waits for the user (BUG-1431).
 */
final class LocalWork {

    private static Pattern words(String p) { return Pattern.compile("(?:" + p + ")"); }

    /** Only lead to the work, or join its words. */
    private static final Pattern GLUE = words("up|what|ce|a|an|the|al|ale|ai|o|un|unei|unui|lui|its?|this|these|that|those|acest\\w*|my|our|all|any|toate|tot|each|every|also|mai|am|are|is|be|to|sa|de|i|we|still|need|needs|have|has|must|will|should|trebuie|raman|ramane|ramas|ramase|"
            + "remaining|remains|left|now|acum|then|apoi|just|only|doar|numai|new|nou[aă]?|noi|noile|other|more|missing|lipsa|lipsesc|failing|failed|unused|\\d+[.)]?|si|and|or|sau"),
        /** Looking, or writing code and text: whatever it is about, it stays in the files. */
        FILES = words("read|reread|citesc|citeste|citirea?|review|revizui\\w*|analy[sz]\\w*|analiz\\w*|investig\\w*|refactor\\w*|document|documenting|documentez|documentarea?|compil\\w*|lint\\w*|verif(?:y|ying|ic|ica|ici|icarea?)|check|checking"),
        /** An activity that is local only by what it is done to. */
        CHANGES = words("implement\\w*|creat(?:e|ing)|creez|creeaza|creare|translat(?:e|ing)|traduc|optimiz\\w*|fix\\w*|repar\\w*|repair\\w*|correct\\w*|corect\\w*|writ(?:e|ing)|scri(?:u|e|ere|erea|i|s)|add|adding|adaug\\w*|updat(?:e|ing)|actualiz\\w*|edit\\w*|complet(?:e|ez|area)|finish|finaliz(?:ez|eaza)|termin|test|testing|testez|testeaza|testarea?|renam(?:e|ing)|redenum\\w*|simplif\\w*|clean(?:ing)?|clear(?:ing)?|curat(?:a|area)?|format|formatting|formatez|formateaza|reset|resetting|resetez|reseteaza"),
        RUNS = words("run|running|rerun|rulez|ruleaza|rularea?"),
        /** What a project is made of. */
        PARTS = words("tests?|test(?:e|ele|elor|ul)|features?|functionalitat\\w*|search|cautare\\w*|translations?|traducer\\w*|code|cod(?:ul|ului)?|parser\\w*|module?s?|modul\\w*|functions?|functi[aeio]\\w*|class(?:es)?|clas[aeă]\\w*|methods?|metod\\w*|imports?|import(?:ul|uri|urile|ului)|exports?|export(?:ul|uri|urile|ului)|docs?|documentation|documentati\\w*|readme|changelog"
            + "|plans?|plan(?:ul|ului|uri|urile)|notes|scripts?|script(?:ul|uri|urile|ului)|forms?|formular\\w*|screens?|ecran\\w*|pages?|pagin\\w*|buttons?|buton\\w*|dialogs?|dialog(?:ul|uri|urile)|components?|component[aeă]\\w*|handlers?|validations?|validar(?:e|ea|ii|ile)|comments?|comentari\\w*"
            + "|bugs?|bug(?:ul|uri|urile)|typos?|errors?|ero(?:are|area|ri|rile)|warnings?|checks?|requirements|cerint\\w*|suites?|suit[aeă]|build|build-?ul|lint\\w*|formatter|formatare|layout|styles?|stil\\w*|templates?|sablo\\w*|variables?|variabil\\w*|constants?|constant[aeă]|reports?|raport(?:ul|ului)?|messages?|mesaj(?:e|ul|ele)?"),
        /** What a project may run on itself. Any other script or job can do anything. */
        CHECKS = words("tests?|test(?:e|ele|elor|ul)|suites?|suit[aeă]|build|build-?ul|lint\\w*|checks?|verificar(?:e|ea|ile)|pytest|junit"),
        /** What such a part is called more closely; and what runs the tests. */
        KINDS = words("unit|unitare?|integration|integrare|regression|regresie|local|locale?|csv|json|xml|html|css|java|python|sql|markdown|api|ui|cli|mvn|npm|maven|gradle|pytest|junit|-\\w+"),
        /** A name in the project, not above it and not of the system. */
        PATH = Pattern.compile("(?![/~.]|.*\\.\\.)[\\w-]+(?:/[\\w.-]+)*(?:/[\\w.-]+|\\.(?:java|py|js|ts|css|html|md|txt|json|xml|ya?ml|sh|sql|kts?|c|h|cpp|rs|go))"),
        /** What it is about: said of the part, not another place. */
        ABOUT = words("for|pentru|despre|about|not|nu"),
        /** Another place, or another action: what follows has to be known too. */
        LEADS = words("with|without|cu|fara|as|on|onto|at|via|through|using|against|over|by|after|before|while|until|when|if|once|unless|so|pe|la|catre|spre|prin|folosind|peste|dupa|inainte|cand|daca|pana|ca|sa|se|because|which|care|that|where|unde"),
        /** Of these the place may have a name of its own, when it is a part of the project: "to the login form". */
        WITHIN = words("of|in|into|to|from|din"),
        /** In Romanian what is said of a part comes after it: "codul mort", "formularul de login". */
        ARTICLED = words("\\w+(?:ul|ele|urile|iile)|cod|teste"),
        /** The name of an action, in either language: one that is not known here is not taken for a thing. */
        ACTION = Pattern.compile("(?!(?:string|parsing|logging|spring|routing|caching|heading|spacing|binding|naming)s?$)\\w{2,}ing|\\w{2,}(?:area|arii|erea|erii|irea|irii)");

    /** Signs that put one action beside another. */
    private static final Pattern JOINED = Pattern.compile("[()\\[\\]{}|&+→–—=<>]+|(?<=\\s)[-/]+(?=\\s)|/(?=\\s)|(?<=\\s)plus(?=\\s)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPLIT = Pattern.compile("[\\s()\\[\\]{}\"'“”„«»*`]+");

    private static boolean is(Pattern p, String w) { return p.matcher(w).matches(); }

    private static boolean known(String w) {
        return is(PARTS, w) || is(KINDS, w) || is(FILES, w) || is(CHANGES, w) || is(RUNS, w) || is(PATH, w);
    }

    /** The parts of what is left that are neither surely local nor ordered by the user; the whole of it when it names nothing. */
    static List<String> unclear(String left, List<String> orders) {
        if (left.endsWith("…")) return List.of(left);          // cut: what it ends with was not read
        List<String> parts = Operation.others(left, orders).stream().flatMap(JOINED::splitAsStream).map(String::strip).filter(c -> !glue(c)).toList();
        if (parts.isEmpty() && Operation.uncovered(left, List.of()).isEmpty()) return List.of(left);
        return parts.stream().filter(c -> !surely(c)).toList();
    }

    private static List<String> split(String clause) {
        return SPLIT.splitAsStream(Router.plain(clause)).map(w -> w.replaceAll("[.,;:!?]+$", "").replaceAll("(?<=\\w)-(?=(?:ul|ului|uri|urile)$)", "")).filter(w -> !w.isEmpty()).toList();
    }

    private static boolean glue(String clause) { return split(clause).stream().allMatch(w -> is(GLUE, w)); }

    /** One clause. */
    static boolean surely(String clause) {
        List<String> all = split(clause);
        int at = 0;
        while (at < all.size() && is(GLUE, all.get(at))) at++;                      // "still need to ..."
        if (at == all.size()) return false;
        // Taken out of the code; the verb itself is no activity known here.
        boolean out = Operation.inCode(Router.plain(clause));
        String head = all.get(at);
        boolean files = is(FILES, head), runs = is(RUNS, head), named = !files && !runs && !is(CHANGES, head) && !out;
        if (named && !known(head)) return false;
        // Each stretch, up to a word that leads elsewhere, stands on a part of the project; what the work is about is only told.
        boolean done = named && part(head, false), part = done, about = false, article = false, strange = false, theirs = false;
        String led = null;
        for (int i = at + 1; i < all.size(); i++) {
            String w = all.get(i);
            if (is(LEADS, w) || is(WITHIN, w) || is(ABOUT, w)) {
                // "The date in the report": then the place has to be a part of the project.
                if (!part && (led != null || strange && !w.matches("in|into|din"))) return false;
                done |= part && (led == null || led.matches("in|into|din"));
                about = is(ABOUT, w);
                led = about ? null : w;
                part = article = strange = theirs = false;
            } else if (is(GLUE, w)) article = true;
            else if (part(w, runs)) {
                part = true;
                theirs = is(ARTICLED, w);
            } else if (!known(w)) {
                if (is(ACTION, w) || w.startsWith("/") || w.startsWith("~") || w.contains("..")) return false;
                if (about || theirs || files && led == null) continue;
                if (named || runs || led != null && (part || !article || !is(WITHIN, led))) return false;
                // Before the part it is its own name; after it another thing: "the build server".
                part = false;
                strange = true;
            } else if (led != null && !is(KINDS, w)) part = true;
        }
        if (led != null && !part || strange && !part) return false;
        return files || done || part && (led == null || led.matches("in|into|din"));
    }

    private static boolean part(String w, boolean runs) { return runs ? is(CHECKS, w) : is(PARTS, w) || is(PATH, w); }

    private LocalWork() {}
}
