package com.aibrain.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Something an answer says is under way: a build, a test run, CI, a command. Each has its own state. It ends only by an end
 * that is surely its own: the one of another, or one that could be of two, ends none, so in doubt the work stays open. What
 * the agent declares in "running" counts besides; words never close that.
 *
 * @param kind  what it is, "" when it is only pointed at ("it is still running")
 * @param which which one: "linux" of "the Linux build"
 */
record Activity(String kind, Set<String> which) {

    /** What an agent starts and has to end; a server, or somebody else's review, is not one. */
    private static final String RUN = "\\b(?:ci|builds?|build-ul\\w*|buildul\\w*|tests?|teste\\w*|testul|suites?|suita|suitei|pipelines?|pipeline-?ul\\w*|workflows?|workflow-?ul\\w*|jobs?|job-?ul\\w*|commands?|comand\\w*|process\\w*|proces\\w*"
        + "|scripts?|script\\w+|deploy\\w*|migra\\w*|compil\\w*|install\\w*|instal\\w*|uploads?|upload-ul|downloads?|download-ul|rular\\w*|runs?|benchmark\\w*|testing|testarea?|analys[ei]s|analiz\\w*|lint\\w*|scans?|scanar\\w*|checks?|verification|verificar\\w*)\\b", GOING = "(?:in progress|under way|queued|in curs|in executie|in desfasurare)";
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
        OVER = Pattern.compile("\\b(?:finished|completed|passed|succeeded|ended|failed|terminat|incheiat|trecut|reusit|picat|esuat)\\b");

    private static final Pattern CLAUSE = Pattern.compile("[.;:,!?\\n]|\\b(?:and|then|but|apoi|si|iar|dar)\\b"),
        /** "Build-ul de Linux rulează.": said of now without any other word. */
        SHORT = Pattern.compile("^[^\\n]* ruleaza\\s*$"), RUNS = Pattern.compile("\\b(?:is|are|'s|'re) (?:running|executing)\\s*$"),
        ENDED_NOW = Pattern.compile("\\b(?:no longer|not|n't|nu mai|nu) (?:is |are )?(?:still )?(?:running|executing|ruleaza)\\b"), NOTHING = Pattern.compile("\\b(?:nothing|none|nimic)\\b(?! (?:else|altceva)).*\\b(?:running|executing|ruleaza)\\b|\\b(?:ruleaza|running) nimic\\b(?! altceva)"),
        ALL = Pattern.compile("\\b(?:everything|all(?: of (?:them|it))?|both|totul|toate|ambele|amandoua)\\b"), IT = Pattern.compile("^\\W*(?:(?:it|they|this|that|acesta|aceasta|asta)\\b|(?:s-a|s-au|a|au)\\b)"),
        /** Where the name of what runs or ended stops. */
        VERB = Pattern.compile("\\b(?:is|are|has|have|was|were|s-a|s-au|a|au|e|este|sunt|nu|not|no longer|still|currently|now|inca|acum|ruleaza|running|finished|completed|passed|succeeded|ended|failed)\\b"),
        LITTLE = Pattern.compile("the|a|an|its|my|our|your|that|this|and|of|for|in|on|at|to|full|whole|new|also|all|then|si|de|la|pe|cu|un|o|final|entire|only|one|doar|both|it|they|i|we|there"),
        QUALIFIER = Pattern.compile("^(?:-\\w+)? (?:(de|pentru|for|of|din) )?(?:the )?([\\p{L}\\p{N}.#_-]+)");
    /** A command or a name between quotes is one word, told from every other. */
    private static final String QUOTE = "comandax";

    private static String plain(String text) {
        return Router.plain(TurnOutcome.SHOWN.matcher(text).replaceAll(m -> " " + QUOTE + Integer.toHexString(m.group().hashCode()) + " ")).replaceAll("[*_`]", "")
            .replaceAll("\\b(?:the )?(?:command|comanda)\\s+(?=" + QUOTE + ")", " ").replaceAll("[ \\t]+", " ");
    }

    /** What the words of {@code text} leave running. */
    static List<Activity> running(String text) {
        List<Activity> on = new ArrayList<>(), named = new ArrayList<>();
        String plain = plain(text);
        Matcher cut = CLAUSE.matcher(plain);
        for (int from = 0, to; from <= plain.length(); from = to) {
            boolean last = !cut.find();
            String c = plain.substring(from, last ? plain.length() : cut.start()).strip();
            to = last ? plain.length() + 1 : cut.end();
            List<Activity> of = subjects(c);
            Matcher m = ACTIVE.matcher(c);
            boolean now = m.find() || !of.isEmpty() && RUNS.matcher(c).find(), brief = !now && !of.isEmpty() && SHORT.matcher(c).find(), over = OVER.matcher(c).find(), stopped = ENDED_NOW.matcher(c).find();
            boolean not = NOT_NOW.matcher(now && ACTIVE.matcher(c).find() ? c.substring(Math.max(0, m.start() - 40), m.end()) : c).find();
            if (NOTHING.matcher(c).find()) {
                on.clear();
            } else if (stopped) ends(on, of.isEmpty() ? called(c) : of, c);
            else if (now || brief) {
                if (!not && !(of.isEmpty() && SERVES.matcher(c).find())) {
                    if (of.isEmpty()) of = called(c);
                    if (of.isEmpty() && named.isEmpty()) of = List.of(new Activity("", Set.of()));
                    for (List<Activity> l : List.of(of, named)) for (Activity a : l) if (!on.contains(a)) on.add(a);
                }
            } else if (over && !NOT_NOW.matcher(c).find()) {
                List<Activity> ended = new ArrayList<>(of.isEmpty() ? called(c) : of);
                ended.addAll(named);
                ends(on, ended, c);
            }
            // "CI and the build are running": the first is named one clause before its verb.
            if (!now && !brief && !over && !stopped && !of.isEmpty() && !last && cut.group().matches("and|si|,")) named.addAll(of);
            else named.clear();
        }
        return on;
    }

    /** The text without the clauses that say how an activity stands. */
    static String without(String text) {
        StringBuilder b = new StringBuilder();
        for (String c : CLAUSE.split(plain(text))) if (!ACTIVE.matcher(c).find() || !SUBJECT.matcher(c).find()) b.append(c).append(" . ");
        return b.toString();
    }

    private static void ends(List<Activity> on, List<Activity> ended, String clause) {
        if (ended.isEmpty()) {
            if (ALL.matcher(clause).find() || IT.matcher(clause).find() && on.size() == 1) on.clear();
        } else for (Activity a : ended) {
            List<Activity> same = on.stream().filter(x -> x.kind().equals(a.kind())).toList();
            // The very one; else "the build" when only one build runs.
            if (!on.remove(a) && same.size() == 1 && a.which().isEmpty() && !a.kind().isEmpty()) on.removeAll(same);
        }
    }

    /** By the words before its verb, when it is none of the usual kinds: "mutation testing", "analiza statică". */
    private static List<Activity> called(String clause) {
        Matcher v = VERB.matcher(clause);
        Set<String> name = new TreeSet<>();
        for (String w : (v.find() ? clause.substring(0, v.start()) : "").split("[^\\p{L}\\p{N}.#_-]+")) if (!w.isEmpty() && !LITTLE.matcher(w).matches() && !ALL.matcher(w).matches()) name.add(w);
        return name.isEmpty() ? List.of() : List.of(new Activity("other", name));
    }

    private static List<Activity> subjects(String clause) {
        List<Activity> out = new ArrayList<>();
        Matcher m = SUBJECT.matcher(clause);
        int end = -9;
        while (m.find()) {
            Set<String> which = new TreeSet<>();
            String word = m.group();
            if (word.startsWith(QUOTE)) which.add(word);
            else {
                String[] before = clause.substring(0, m.start()).strip().split("[^\\p{L}\\p{N}.#_-]+");
                for (int i = before.length - 1; i >= 0 && i >= before.length - 2; i--) {
                    if (before[i].isEmpty() || LITTLE.matcher(before[i]).matches() || VERB.matcher(before[i]).matches()) break;
                    which.add(before[i]);
                }
                Matcher after = QUALIFIER.matcher(clause.substring(m.end()));
                if (after.find() && (after.group(1) != null || after.group(2).matches("#?\\d[\\w.]*")) && !LITTLE.matcher(after.group(2)).matches()) which.add(after.group(2));
            }
            // "The test suite", "the build job": one thing under two names.
            if (m.start() - end == 1 && !out.isEmpty() && !word.startsWith(QUOTE)) {
                end = m.end();
                Activity first = out.get(out.size() - 1);
                Set<String> both = new TreeSet<>(first.which());
                both.addAll(which);
                both.remove(clause.substring(m.start() - 1 - lengthBefore(clause, m.start()), m.start() - 1));
                out.set(out.size() - 1, new Activity(first.kind(), both));
                continue;
            }
            end = m.end();
            Activity a = new Activity(word.length() > 4 ? word.substring(0, 4) : word, which);
            if (!out.contains(a)) out.add(a);
        }
        return out;
    }

    private static int lengthBefore(String clause, int at) {
        int i = at - 1;
        while (i > 0 && clause.charAt(i - 1) != ' ') i--;
        return at - 1 - i;
    }
}
