package com.aibrain.chat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Who works where, in this process: the agents working on a turn, per thread; the messages waiting
 * for them; the checks and commands running. Every engine of the process (the desktop tab and the
 * web server it runs) shares it. One lock guards all of it: {@code Agenda.class}.
 */
final class Agenda {

    private Agenda() {}

    // ---- agents at work ----

    /** Agents working, per thread. Another agent of the same thread can take a message meanwhile. */
    private static final Map<Long, Map<String, TurnRun>> WORKING = new HashMap<>();

    /**
     * The project directory of each thread in WORKING: the threads of one project (topics) share
     * its files, so their turns overlap and undoing changes waits for all of them.
     */
    private static final Map<Long, Path> ROOTS = new HashMap<>();

    /** Take {@code agents} of the thread for a turn in {@code root}; throws when one of them works. */
    static synchronized Map<String, TurnRun> claim(long thread, Path root, List<String> agents) throws ChatEngine.BusyException {
        Map<String, TurnRun> working = WORKING.computeIfAbsent(thread, k -> new HashMap<>());
        String why = busyMessage(working.keySet(), agents);
        if (why != null) throw new ChatEngine.BusyException(why);
        ROOTS.put(thread, root);
        List<TurnRun> project = projectRuns(root);
        boolean together = !project.isEmpty() || agents.size() > 1;
        if (together) for (TurnRun r : project) r.overlap = true;
        Map<String, TurnRun> mine = new HashMap<>();
        for (String a : agents) {
            TurnRun r = new TurnRun();
            r.overlap = together;
            r.hold = Workspace.share(root);
            working.put(a, r);
            mine.put(a, r);
        }
        return mine;
    }

    /** Turns in progress in any thread of the project at {@code root}. */
    static synchronized List<TurnRun> projectRuns(Path root) {
        List<TurnRun> out = new ArrayList<>();
        for (Map.Entry<Long, Map<String, TurnRun>> e : WORKING.entrySet())
            if (root.equals(ROOTS.get(e.getKey()))) out.addAll(e.getValue().values());
        return out;
    }

    /** The agent is free again, if {@code run} is still its turn; a message waiting for it starts now. */
    static synchronized void release(long thread, String agent, TurnRun run) {
        Map<String, TurnRun> working = WORKING.get(thread);
        run.leave();
        if (working != null && working.remove(agent, run)) dispatch(thread);
        Agenda.class.notifyAll();
    }

    /** The agent goes on by itself: {@code next} takes the place of its turn {@code was}, resting until {@link #alone}. */
    static synchronized boolean replace(long thread, String agent, TurnRun was, TurnRun next) {
        Map<String, TurnRun> working = WORKING.get(thread);
        next.resting = true;
        if (was.stopped || working == null || !working.replace(agent, was, next)) return false;
        was.leave();
        Agenda.class.notifyAll();
        return true;
    }

    /**
     * Wait until no other turn works in the folder, then take it: two turns that nobody asked for together never
     * write the same files, in this process or in another one ({@link Workspace}). False when the user stopped it, wrote to the agent meanwhile, or it took too long.
     */
    static synchronized boolean alone(long thread, String agent, Path root, TurnRun run, long ms) throws InterruptedException, java.io.IOException {
        long end = System.currentTimeMillis() + ms;
        while (true) {
            if (run.stopped || awaits(thread, agent)) return false;
            if (projectRuns(root).stream().allMatch(r -> r == run || r.resting) && (run.hold = Workspace.own(root)) != null) {
                run.resting = false;
                return true;
            }
            long left = end - System.currentTimeMillis();
            if (left <= 0) return false;
            Agenda.class.wait(Math.min(left, 500));     // another process does not wake it
        }
    }

    /** A message of the user waits for the agent: it goes before anything AIBRAIN would do by itself. */
    static synchronized boolean awaits(long thread, String agent) {
        return QUEUES.getOrDefault(thread, List.of()).stream().anyMatch(q -> q.route.recipients().contains(agent));
    }

    /** Stop: nothing goes on after these turns ({@code thread} null: of every thread; {@code agent} null: of every agent). True when there was one. */
    static synchronized boolean stop(Long thread, String agent) {
        boolean any = false;
        for (Map.Entry<Long, Map<String, TurnRun>> e : WORKING.entrySet())
            for (Map.Entry<String, TurnRun> r : e.getValue().entrySet())
                if ((thread == null || thread.equals(e.getKey())) && (agent == null || agent.equals(r.getKey()))) r.getValue().stopped = any = true;
        Agenda.class.notifyAll();
        return any;
    }

    /** The agent's turn in progress in the thread, or null. */
    static synchronized TurnRun run(long thread, String agent) {
        Map<String, TurnRun> working = WORKING.get(thread);
        return working == null ? null : working.get(agent);
    }

    /** Agents of the thread at work, in {@link ChatEngine#AGENTS} order. */
    static synchronized List<String> working(long thread) {
        Map<String, TurnRun> w = WORKING.get(thread);
        List<String> out = new ArrayList<>();
        for (String a : ChatEngine.AGENTS) if (w != null && w.containsKey(a)) out.add(a);
        return out;
    }

    /** Why a message to {@code recipients} cannot go now (Romanian), or null when it can. */
    static synchronized String busyMessage(long thread, List<String> recipients) {
        Map<String, TurnRun> w = WORKING.get(thread);
        return busyMessage(w == null ? Set.of() : w.keySet(), recipients);
    }

    private static String busyMessage(Set<String> working, List<String> recipients) {
        List<String> busy = new ArrayList<>();
        for (String a : recipients) if (working.contains(a)) busy.add(a);
        if (busy.isEmpty()) return null;
        String who = busy.size() == 2 ? "Claude și Codex lucrează" : name(busy.get(0)) + " lucrează";
        if (recipients.size() > busy.size()) {
            String free = recipients.stream().filter(a -> !busy.contains(a)).findFirst().orElse("");
            return who + " încă la mesajul anterior: trimite acum doar @" + free + ", sau așteaptă.";
        }
        return who + " încă la mesajul anterior: așteaptă răspunsul sau apasă Stop.";
    }

    private static String name(String agent) {
        return agent.equals("claude") ? "Claude" : agent.equals("codex") ? "Codex" : agent;
    }

    // ---- the queue: messages to agents that work, sent by themselves when they are free ----

    /** A message waiting in a thread's queue; {@code starting} once its agents are taken. */
    static final class QueuedMessage {
        final int id;
        final ChatEngine.Route route;
        final Path root;
        final String topic;
        final Path workdir;
        boolean starting;

        QueuedMessage(int id, ChatEngine.Route route, Path root, String topic, Path workdir) {
            this.id = id;
            this.route = route;
            this.root = root;
            this.topic = topic;
            this.workdir = workdir;
        }
    }

    /** Waiting messages of each thread, in order. */
    private static final Map<Long, List<QueuedMessage>> QUEUES = new HashMap<>();
    private static final AtomicInteger QUEUE_IDS = new AtomicInteger();

    /** The agents taken for a message ({@code runs}), or the id of the message put in the queue. */
    record Taken(int queued, Map<String, TurnRun> runs) {}

    /**
     * Take the recipients now, or put the message in the thread's queue when one of them works or
     * has a message waiting already (the order to each agent stays the order they were written).
     */
    static synchronized Taken claimOrQueue(long thread, ChatEngine.Route route, Path root, String topic, Path workdir)
            throws ChatEngine.BusyException {
        if (mustWait(thread, route.recipients())) {
            QueuedMessage q = new QueuedMessage(QUEUE_IDS.incrementAndGet(), route, root, topic, workdir);
            QUEUES.computeIfAbsent(thread, k -> new ArrayList<>()).add(q);
            return new Taken(q.id, null);
        }
        return new Taken(0, claim(thread, workdir, route.recipients()));
    }

    /** A recipient works, or has an earlier message waiting. */
    private static boolean mustWait(long thread, List<String> recipients) {
        Map<String, TurnRun> w = WORKING.getOrDefault(thread, Map.of());
        for (String a : recipients) if (w.containsKey(a)) return true;
        for (QueuedMessage q : QUEUES.getOrDefault(thread, List.of()))
            for (String a : recipients) if (q.route.recipients().contains(a)) return true;
        return false;
    }

    /** Start every waiting message whose agents are free and have nothing waiting before it. */
    private static synchronized void dispatch(long thread) {
        List<QueuedMessage> l = QUEUES.get(thread);
        if (l == null) return;
        Set<String> before = new HashSet<>();
        Map<String, TurnRun> w = WORKING.getOrDefault(thread, Map.of());
        for (QueuedMessage q : l) {
            List<String> to = q.route.recipients();
            boolean free = !q.starting && to.stream().noneMatch(a -> w.containsKey(a) || before.contains(a));
            before.addAll(to);
            if (!free) continue;
            Map<String, TurnRun> runs;
            try {
                runs = claim(thread, q.workdir, to);
            } catch (ChatEngine.BusyException e) {
                continue;   // not free after all
            }
            q.starting = true;
            Thread t = new Thread(() -> ChatEngine.sendQueued(thread, q, runs), "aibrain-queued");
            t.setDaemon(true);
            t.start();
        }
    }

    static synchronized void unqueue(long thread, QueuedMessage q) {
        List<QueuedMessage> l = QUEUES.get(thread);
        if (l != null && l.remove(q) && l.isEmpty()) QUEUES.remove(thread);
    }

    /** The thread's waiting messages, in order. */
    static synchronized List<ChatEngine.Queued> queued(long thread) {
        List<ChatEngine.Queued> out = new ArrayList<>();
        for (QueuedMessage q : QUEUES.getOrDefault(thread, List.of()))
            out.add(new ChatEngine.Queued(q.id, q.route.recipients(), q.route.text(), q.starting));
        return out;
    }

    /** Take a waiting message out of the queue; false when it is not there (sent or dropped already). */
    static synchronized boolean cancelQueued(long thread, int id) throws ChatEngine.BusyException {
        List<QueuedMessage> l = QUEUES.getOrDefault(thread, List.of());
        for (QueuedMessage q : l) {
            if (q.id != id) continue;
            if (q.starting) throw new ChatEngine.BusyException("Mesajul pleacă deja.");
            unqueue(thread, q);
            dispatch(thread);   // a later message may have waited only behind this one
            return true;
        }
        return false;
    }

    /** Stop: what waited would start as soon as the stopped agents are free, so it goes too. */
    static synchronized void dropQueued() {
        for (List<QueuedMessage> l : QUEUES.values()) l.removeIf(q -> !q.starting);
        QUEUES.values().removeIf(List::isEmpty);
    }

    /**
     * Stop in one thread: its waiting messages to {@code agent} (null: to anyone) go too; a message
     * that also goes to the other agent goes as well, since it would start this one again.
     */
    static synchronized void dropQueued(long thread, String agent) {
        List<QueuedMessage> l = QUEUES.get(thread);
        if (l == null) return;
        l.removeIf(q -> !q.starting && (agent == null || q.route.recipients().contains(agent)));
        if (l.isEmpty()) QUEUES.remove(thread);
    }

    // ---- checks and commands running ----

    /** A check (after answer #id) or a command (negative id) running since {@code start}. */
    record CheckRun(int id, String label, long start) {}

    /** Checks of each thread. */
    private static final Map<Long, List<CheckRun>> CHECKS = new HashMap<>();

    static synchronized void checkStarted(long thread, CheckRun c) {
        CHECKS.computeIfAbsent(thread, k -> new ArrayList<>()).add(c);
    }

    static synchronized void checkEnded(long thread, CheckRun c) {
        List<CheckRun> l = CHECKS.get(thread);
        if (l != null) {
            l.remove(c);
            if (l.isEmpty()) CHECKS.remove(thread);
        }
        Agenda.class.notifyAll();
    }

    /** The thread's checks running now. */
    static synchronized List<CheckRun> checks(long thread) {
        return new ArrayList<>(CHECKS.getOrDefault(thread, List.of()));
    }

    /** Wait until no check of the thread runs. */
    static synchronized void awaitChecks(long thread) throws InterruptedException {
        while (CHECKS.containsKey(thread)) Agenda.class.wait();
    }
}
