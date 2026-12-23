package com.aibrain.chat;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Who works in a folder, across every AIBRAIN process of the user (the desktop app, the phone service, a terminal):
 * locks on two bytes of ~/.aibrain/workspaces.lock per folder, found by its real path. A turn AIBRAIN starts by itself
 * owns the folder; a turn the user asks for only shows that somebody works there and never waits. The system drops the
 * locks of a process that ends, however it ends. Its agent may go on without it: every agent is also written in
 * ~/.aibrain/workers before it gets its work, and while one of a folder lives nobody owns that folder.
 */
final class Workspace {

    /** What a turn holds of a folder until it closes it. */
    static final class Hold implements AutoCloseable {
        private final long at;
        private final boolean own;
        private boolean closed;

        private Hold(long at, boolean own) {
            this.at = at;
            this.own = own;
        }

        @Override public void close() { Workspace.close(this); }
    }

    /** The locks of this process by position (even: somebody works, odd: the owner), with how many turns share each. */
    private static final Map<Long, FileLock> LOCKS = new HashMap<>();
    private static final Map<Long, Integer> SHARED = new HashMap<>();
    /** One channel for the whole process: closing any other on the same file would drop the locks held through this one. */
    private static FileChannel channel;

    /** Show that a turn of the user works in {@code dir}. Null when it cannot be shown: the turn runs all the same. */
    static synchronized Hold share(Path dir) {
        try {
            long at = position(dir);
            if (!SHARED.containsKey(at)) {
                FileLock l = null;
                // Another process holds this byte only for an instant, while it looks whether anybody works here.
                for (int i = 0; i < 40 && l == null; i++) {
                    if (i > 0) Thread.sleep(5);
                    l = file().tryLock(at, 1, true);
                }
                if (l == null) return null;
                LOCKS.put(at, l);
            }
            SHARED.merge(at, 1, Integer::sum);
            return new Hold(at, false);
        } catch (IOException e) {
            System.err.println("aibrain-chat: folderul nu a putut fi marcat ca folosit: " + e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            closeIdle();
        }
    }

    /**
     * {@code p}, just started in {@code dir} and not told yet what to do, is an agent at work there until it ends: without
     * this process its input ends too, so one that has work is always written. Throws when that cannot be done for a turn
     * that owns the folder; a turn the user asked for runs all the same.
     */
    static void worker(Path dir, Process p) throws IOException {
        Path mark;
        try {
            String born = born(p.pid());
            if (born == null) return;      // ended already
            mark = Files.createDirectories(workers()).resolve(record(position(dir), p.pid(), born));
            // Whole or not at all, and twice: in its name and inside.
            Path fresh = Files.writeString(mark.resolveSibling(NEW + mark.getFileName()), mark.getFileName().toString());
            Files.move(fresh, mark, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            synchronized (Workspace.class) {
                if (LOCKS.containsKey(position(dir) + 1)) throw e;
            }
            System.err.println("aibrain-chat: agentul nu a putut fi trecut în evidență: " + e.getMessage());
            return;
        }
        p.onExit().thenRun(() -> {
            try {
                Files.deleteIfExists(mark);
            } catch (IOException e) {
                // the next look finds that it ended
            }
        });
    }

    private static Path workers() {
        return Agents.home().resolve(".aibrain/workers");
    }

    /** Which folder, which process, when it started, in which boot and, after it, what tells a damaged one: of the folder, of it all. */
    private static final Pattern RECORD = Pattern.compile("([0-9a-f]{1,16})\\.([1-9]\\d{0,9})\\.(\\d{1,19}\\.(?:[0-9a-f]{32}|0))-([0-9a-f]{8})([0-9a-f]{8})"), FOLDER = Pattern.compile("([0-9a-f]{1,16})\\..*-([0-9a-f]{8})[0-9a-f]{8}");
    /** A record being written: its agent has no work yet, and gets none if this process ends here. */
    private static final String NEW = ".new-";

    static String record(long at, long pid, String born) {
        String folder = Long.toHexString(at), of = folder + "." + pid + "." + born;
        return of + "-" + check(folder) + check(of);
    }

    private static String check(String text) {
        CRC32 c = new CRC32();
        c.update(text.getBytes(StandardCharsets.UTF_8));
        return Long.toHexString(1L << 32 | c.getValue()).substring(1);      // eight digits
    }

    /**
     * An agent works in the folder, whether the process that started it still lives or not. A record says who by its name and
     * by its content; a whole copy of the two is enough. Only one that surely ended is forgotten. Throws when a record that
     * may be of this folder is damaged in both: whether its agent lives is not known.
     */
    private static boolean worked(long at) throws IOException {
        if (Files.notExists(workers())) return false;
        String here = Long.toHexString(at);
        boolean any = false;
        Path unknown = null;
        try (var all = Files.newDirectoryStream(workers())) {
            for (Path f : all) {
                String name = f.getFileName().toString();
                if (name.startsWith(NEW)) continue;
                boolean whole = false, lives = false, may = false, elsewhere = false;
                for (String copy : new String[]{name, inside(f)}) {
                    Matcher m = RECORD.matcher(copy), folder = FOLDER.matcher(copy);
                    if (m.matches() && copy.equals(record(Long.parseUnsignedLong(m.group(1), 16), Long.parseLong(m.group(2)), m.group(3)))) {
                        whole = true;
                        if (!m.group(3).equals(born(Long.parseLong(m.group(2))))) continue;
                        lives = true;
                        any |= m.group(1).equals(here);
                    } else if (folder.matches() && folder.group(2).equals(check(folder.group(1)))) {
                        if (folder.group(1).equals(here)) may = true; else elsewhere = true;
                    }
                }
                if (!whole && !beforeThisBoot(f)) {
                    if (may || !elsewhere) unknown = f;
                } else if (!lives) Files.deleteIfExists(f);
            }
        } catch (java.nio.file.DirectoryIteratorException | NumberFormatException e) {
            throw new IOException(e);
        }
        if (!any && unknown != null) throw new IOException("evidența unui agent e deteriorată și nu se știe dacă el mai lucrează: " + unknown
            + "; după ce verifici că niciun agent rămas nu mai lucrează, șterge fișierul sau repornește calculatorul");
        return any;
    }

    private static String inside(Path f) {
        try {
            return Files.size(f) > 200 ? "" : Files.readString(f, StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            return "";     // the name may still say it
        }
    }

    /** Written before the machine started: whatever it says, its process is gone. */
    private static boolean beforeThisBoot(Path f) {
        try {
            for (String l : Files.readAllLines(Path.of("/proc/stat"))) if (l.startsWith("btime ")) return Files.getLastModifiedTime(f).toMillis() / 1000 < Long.parseLong(l.substring(6).strip());
        } catch (IOException | NumberFormatException e) {
            // not known
        }
        return false;
    }

    /**
     * When a process started, to tell it from a later one with the same pid; null when it does not run. On Linux by the
     * kernel's own count and the boot it belongs to, which setting the clock does not change.
     */
    private static String born(long pid) throws IOException {
        Path boot = Path.of("/proc/sys/kernel/random/boot_id");
        if (Files.isReadable(boot)) {
            String stat;
            try {
                stat = Files.readString(Path.of("/proc/" + pid + "/stat"), StandardCharsets.ISO_8859_1);
            } catch (IOException e) {
                if (ProcessHandle.of(pid).isPresent()) throw e;
                return null;
            }
            String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            return f[0].matches("[ZX]") ? null : f[19] + "." + Files.readString(boot).strip().replace("-", "");
        }
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(h -> h.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L) + ".0").orElse(null);
    }

    /** Take {@code dir} for a turn that starts by itself; null while anybody works there. Throws when it cannot be known. */
    static synchronized Hold own(Path dir) throws IOException {
        long at = position(dir);
        if (SHARED.containsKey(at) || LOCKS.containsKey(at + 1)) return null;
        try {
            // First the owner's byte, then a look at the other: of two processes that come together only one passes.
            FileLock mine = file().tryLock(at + 1, 1, false);
            if (mine == null) return null;
            boolean free = false;
            try {
                FileLock nobody = file().tryLock(at, 1, false);
                if (nobody != null) {
                    nobody.release();
                    free = !worked(at);
                }
            } finally {
                if (!free) mine.release();
            }
            if (!free) return null;
            LOCKS.put(at + 1, mine);
            return new Hold(at + 1, true);
        } finally {
            closeIdle();
        }
    }

    private static synchronized void close(Hold h) {
        if (h.closed) return;
        h.closed = true;
        if (!h.own && SHARED.merge(h.at, -1, Integer::sum) > 0) return;
        SHARED.remove(h.at);
        try {
            LOCKS.remove(h.at).release();
        } catch (IOException e) {
            System.err.println("aibrain-chat: folderul nu a fost eliberat: " + e.getMessage());
        }
        closeIdle();
    }

    private static FileChannel file() throws IOException {
        if (channel == null) {
            Path dir = Agents.home().resolve(".aibrain");
            Files.createDirectories(dir);
            channel = FileChannel.open(dir.resolve("workspaces.lock"), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        }
        return channel;
    }

    /** With nothing held the file is closed: one that was deleted meanwhile is opened again by its name. */
    private static void closeIdle() {
        if (channel == null || !LOCKS.isEmpty()) return;
        try {
            channel.close();
        } catch (IOException e) {
            // nothing was held through it
        }
        channel = null;
    }

    /** Two bytes per folder, from the hash of its real path: a link to a folder is that folder. */
    private static long position(Path dir) throws IOException {
        Path real;
        try {
            real = dir.toRealPath();
        } catch (IOException e) {
            real = dir.toAbsolutePath().normalize();   // gone: its name still tells it apart
        }
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(real.toString().getBytes(StandardCharsets.UTF_8));
            return (java.nio.ByteBuffer.wrap(h).getLong() >>> 3) << 1;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private Workspace() {}
}
