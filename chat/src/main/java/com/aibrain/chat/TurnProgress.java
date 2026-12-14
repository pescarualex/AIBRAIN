package com.aibrain.chat;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A turn's progress, saved in the database while the agent works (table chat_running): the steps so
 * far, the CLI session and the CLI process. When the process that runs the turn dies (the desktop
 * session ends, the PC freezes, the app is killed), the row stays behind, so the next AIBRAIN process
 * shows the turn as cut short, with its steps, instead of losing it ({@link ChatEngine}).
 *
 * <p>Other processes on the same database (the phone service, the desktop app, a terminal chat) read
 * the rows too: they show who works and refuse a second turn of the same agent in the same thread; their
 * Stop reaches the turn through the row's stop flag, which is read here at every save.
 */
final class TurnProgress implements AutoCloseable {

    /** This process, as rows name it: "pid@start-millis" (a pid alone may be reused after a reboot). */
    static final String ME = identity(ProcessHandle.current());

    /** How often the progress is saved (and a Stop from elsewhere noticed). */
    static final long SAVE_MS = saveMs();

    private static final ScheduledExecutorService TICK = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "aibrain-turn-progress");
        t.setDaemon(true);
        return t;
    });

    private final ChatStore store;
    private final long thread;
    private final String agent;
    private final TurnRun run;
    private final Agents.Owner owner;
    private volatile String session;
    private ScheduledFuture<?> saving;

    private TurnProgress(ChatStore store, long thread, String agent, TurnRun run, Agents.Owner owner) {
        this.store = store;
        this.thread = thread;
        this.agent = agent;
        this.run = run;
        this.owner = owner;
    }

    /** Start saving the turn of {@code agent} on #seq; never fails the turn (a broken save is only logged). */
    static TurnProgress start(ChatStore store, long thread, String agent, int seq, TurnRun run, Agents.Owner owner) {
        TurnProgress p = new TurnProgress(store, thread, agent, run, owner);
        try {
            store.startRunning(thread, agent, seq, ME);
            p.saving = TICK.scheduleWithFixedDelay(p::tick, SAVE_MS, SAVE_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            System.err.println("aibrain-chat: progresul turei nu va fi salvat: " + e.getMessage());
        }
        return p;
    }

    /** The CLI session, as soon as it is known: a turn cut short keeps it, so the agent can go on. */
    void session(String id) {
        session = id;
    }

    private synchronized void tick() {
        try {
            // Saved every time, also when nothing new happened: updated_at is the turn's last sign of life.
            Process cli = owner.process;
            boolean stop = store.saveRunning(thread, agent, ME, cli == null ? null : identity(cli.toHandle()), session,
                run.snapshot());
            if (stop) Agents.cancel(thread, agent);
        } catch (Exception e) {
            // the database is busy or closed: try again at the next tick
        }
    }

    /** Stop saving (the answer, stored with {@link ChatStore#endRunning}, takes over). */
    @Override
    public synchronized void close() {
        if (saving != null) saving.cancel(false);
    }

    // ---------------------------------------------------------------- processes

    static String identity(ProcessHandle h) {
        long start = h.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
        return h.pid() + "@" + start;
    }

    /** The process named "pid@start" by {@link #identity}, while it still runs; empty when gone. */
    static Optional<ProcessHandle> find(String id) {
        if (id == null) return Optional.empty();
        int at = id.indexOf('@');
        try {
            long pid = Long.parseLong(at < 0 ? id : id.substring(0, at));
            long start = at < 0 ? 0 : Long.parseLong(id.substring(at + 1));
            return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).filter(h -> start == 0
                || h.info().startInstant().map(i -> i.toEpochMilli() == start).orElse(true));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    static boolean alive(String id) {
        return id.equals(ME) || find(id).isPresent();
    }

    private static long saveMs() {
        try {
            long v = Long.parseLong(System.getenv().getOrDefault("AIBRAIN_CHAT_SAVE_MS", "3000").strip());
            return v > 0 ? v : 3000;
        } catch (NumberFormatException e) {
            return 3000;
        }
    }
}
