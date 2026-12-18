package com.aibrain.memory;

/**
 * Command dispatcher. Ported from the original ingest.py.
 *
 * Usage: java -jar memory.jar <subcommand> [args]
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: java -jar memory.jar <subcommand> [args]  (ingest, pending, spine, set-segments, "
                + "semantic-sync, search, recall, stats, ...)");
            System.exit(2);
        }
        String cmd = args[0];
        switch (cmd) {
            case "ingest"       -> Ingest.run(args);
            case "ingest-codex" -> Ingest.runCodex();
            case "recall"       -> Recall.recall(args);
            case "hook"         -> Recall.hook();
            case "search"       -> Search.search(args);
            case "context"      -> {
                if (args.length >= 3 && args[2].matches("\\d+")) Search.context(args);
                else RelevantContext.run(args);
            }
            case "relevant-context" -> RelevantContext.run(args);
            case "project-profile" -> ProjectProfile.run(args);
            case "queue-status" -> Search.queueStatus();
            case "memory-add" -> Memories.add();
            case "memory-find" -> Memories.find(args);
            case "memory-link" -> Memories.link();
            case "memory-links" -> Memories.links(args);
            case "memory-state" -> Memories.update(args);
            case "exclude" -> Privacy.exclude(args, true);
            case "include" -> Privacy.exclude(args, false);
            case "exclusions" -> Privacy.list();
            case "forget-session" -> Privacy.forget(args);
            case "semantic-index" -> Semantic.index(args);
            case "semantic-sync" -> Semantic.sync(args);
            case "semantic-search" -> Semantic.search(args);
            case "stats"        -> Search.stats();
            case "pending"      -> Search.pending(args);
            case "spine"        -> Search.spine(args);
            case "segments"     -> Search.segments(args);
            case "set-segments" -> Search.setSegments(args);
            default -> System.err.println("Unknown subcommand: " + cmd);
        }
    }

    private Main() {}
}
