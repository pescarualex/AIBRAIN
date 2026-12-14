package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The web chat for the phone as a systemd user service, outside the desktop app: the agents it starts
 * keep working when the app is closed or the desktop session ends (the app's own processes go with it).
 *
 * <p>The service writes {@code web-service.json} (owner-only) while it listens: its process, how the
 * phone reaches it and the notes to show. The desktop app reads it for the QR code; the pairing code
 * itself goes through {@link WebAccess}, which both processes share.
 */
public final class PhoneService {

    /** The unit, in ~/.config/systemd/user. */
    public static final String UNIT = "aibrain-phone.service";

    private static final ObjectMapper M = new ObjectMapper();

    private PhoneService() {}

    /** What the running service wrote about itself. */
    public record State(String owner, String base, boolean https, String address, List<String> notes) {
        /** A new one-time link for pairing a device (the QR code). */
        public String pairingUrl() throws IOException {
            return base + "/login?t=" + WebAccess.open().newPairingCode();
        }
    }

    static Path stateFile() {
        return ChatServer.stateDir().resolve("web-service.json");
    }

    /** Called by the server started with {@code --serve}: say where it listens; removed when it stops. */
    static void announce(ChatServer.Handle h) {
        ObjectNode o = M.createObjectNode();
        o.put("owner", TurnProgress.ME);
        o.put("base", h.base());
        o.put("https", h.https);
        o.put("address", h.address);
        var notes = o.putArray("notes");
        h.notes.forEach(notes::add);
        try {
            Path f = stateFile();
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, M.writerWithDefaultPrettyPrinter().writeValueAsBytes(o));
            WebAccess.ownerOnly(tmp);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            System.err.println("[web] starea serviciului nu a putut fi scrisă: " + e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                // Only our own: a newer server may have taken the file meanwhile.
                State s = state();
                if (s != null && s.owner().equals(TurnProgress.ME)) Files.deleteIfExists(stateFile());
            } catch (IOException ignore) {
                // gone already
            }
        }));
    }

    /** The server that listens now (its process is alive), or null. */
    public static State state() {
        try {
            Path f = stateFile();
            if (!Files.exists(f)) return null;
            JsonNode n = M.readTree(f.toFile());
            String owner = n.path("owner").asText("");
            if (owner.isEmpty() || !TurnProgress.alive(owner)) return null;
            List<String> notes = new ArrayList<>();
            n.path("notes").forEach(x -> notes.add(x.asText()));
            return new State(owner, n.path("base").asText(), n.path("https").asBoolean(), n.path("address").asText(""), notes);
        } catch (IOException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- systemd

    /** Whether this user has a systemd user manager to run the service. */
    public static boolean available() {
        return run(List.of("systemctl", "--user", "show-environment"), 5).exit == 0;
    }

    static Path unitFile() {
        String config = System.getenv("XDG_CONFIG_HOME");
        Path base = config != null && !config.isBlank() ? Path.of(config)
            : Path.of(System.getProperty("user.home"), ".config");
        return base.resolve("systemd/user").resolve(UNIT);
    }

    /**
     * The unit that runs {@code command} (the app's launcher with {@code --phone-service}, or {@code
     * dual-cli --serve --auto}). It gets the PATH of the app (the agents' CLIs) and the AIBRAIN settings
     * of its environment; it restarts when it fails (Tailscale not up yet at boot).
     */
    static String unit(List<String> command, Map<String, String> env) {
        StringBuilder b = new StringBuilder();
        b.append("# Written by the AIBRAIN desktop app (Chat → Telefon). Turn it off from there.\n");
        b.append("[Unit]\nDescription=AIBRAIN chat pentru telefon (prin Tailscale)\n");
        b.append("After=network-online.target\nWants=network-online.target\n\n");
        b.append("[Service]\nType=simple\n");
        b.append("ExecStart=").append(String.join(" ", command.stream().map(PhoneService::quote).toList())).append('\n');
        env.forEach((k, v) -> {
            if (k.equals("PATH") || k.startsWith("AIBRAIN_"))
                b.append("Environment=").append(quote(k + "=" + v)).append('\n');
        });
        b.append("Restart=on-failure\nRestartSec=15\n");
        // The agents get SIGTERM with the server; their answers are stored as stopped, then it exits.
        b.append("TimeoutStopSec=30\n\n");
        b.append("[Install]\nWantedBy=default.target\n");
        return b.toString();
    }

    /** systemd quoting: one word, with spaces, quotes, backslashes and % kept. */
    static String quote(String s) {
        String q = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%");
        return q.matches("[A-Za-z0-9_./:=@+,-]+") ? q : "\"" + q + "\"";
    }

    /**
     * Write the unit (when it changed), enable it and start it; ask that this user's services keep
     * running without a desktop session (linger). Returns warnings (Romanian), empty when all went well.
     */
    public static List<String> enable(List<String> command) throws IOException {
        List<String> warnings = new ArrayList<>();
        Path f = unitFile();
        String text = unit(command, System.getenv());
        boolean changed = !Files.exists(f) || !Files.readString(f, StandardCharsets.UTF_8).equals(text);
        if (changed) {
            Files.createDirectories(f.getParent());
            Files.writeString(f, text, StandardCharsets.UTF_8);
            check(run(List.of("systemctl", "--user", "daemon-reload"), 20), "daemon-reload");
        }
        check(run(List.of("systemctl", "--user", "enable", UNIT), 20), "enable");
        // A changed unit (a new app version) replaces the running server.
        check(run(List.of("systemctl", "--user", changed ? "restart" : "start", UNIT), 30), "start");
        if (!lingering()) {
            Out o = run(List.of("loginctl", "enable-linger"), 20);
            if (o.exit != 0)
                warnings.add("Serviciul merge, dar se oprește la ieșirea din sesiune: rulează o dată „loginctl enable-linger” ("
                    + o.text.strip() + ").");
        }
        return warnings;
    }

    /** Stop the service and keep it from starting again (the unit file stays). */
    public static void disable() throws IOException {
        check(run(List.of("systemctl", "--user", "disable", "--now", UNIT), 40), "disable");
    }

    /** Whether the service is enabled (it starts with the user's session, or at boot with linger). */
    public static boolean enabled() {
        return Files.exists(unitFile()) && run(List.of("systemctl", "--user", "is-enabled", UNIT), 5).exit == 0;
    }

    /** The last lines of the service's log, for an error message. */
    public static String journal(int lines) {
        return run(List.of("journalctl", "--user", "-u", UNIT, "-n", String.valueOf(lines), "--no-pager", "-o", "cat"), 10).text;
    }

    static boolean lingering() {
        String user = System.getProperty("user.name");
        return run(List.of("loginctl", "show-user", user, "-p", "Linger", "--value"), 5).text.strip().equals("yes");
    }

    private static void check(Out o, String what) throws IOException {
        if (o.exit != 0) throw new IOException("systemctl " + what + ": " + o.text.strip());
    }

    record Out(int exit, String text) {}

    static Out run(List<String> cmd, int seconds) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Out(-1, "timeout: " + String.join(" ", cmd));
            }
            return new Out(p.exitValue(), new String(out, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new Out(-1, String.valueOf(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Out(-1, "întrerupt");
        }
    }
}
