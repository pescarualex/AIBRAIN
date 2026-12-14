package com.aibrain.desktop;

import com.aibrain.chat.ChatServer;
import com.aibrain.chat.PhoneService;
import com.aibrain.chat.WebAccess;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

/**
 * The web chat for the phone ({@link ChatServer}): on/off from the Chat tab, remembered between launches.
 * It picks the way itself: HTTPS behind {@code tailscale serve} when that is set up, else HTTP on the
 * Tailscale interface; never another network.
 *
 * <p>In the installed app it runs as a systemd user service ({@link PhoneService}), in a process of its
 * own: the agents started from the phone keep working when this window closes or the desktop session
 * ends. Run from the build (no launcher to give the service), it runs inside the app as before.
 */
final class PhoneAccess {

    /** How the phone reaches the chat now: what the QR dialog shows. */
    record Link(boolean https, List<String> notes, Pairing pairing, WebAccess access) {
        String pairingUrl() {
            try {
                return pairing.url();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    @FunctionalInterface
    interface Pairing {
        String url() throws IOException;
    }

    private static final String PREF = "phoneAccess";
    private final Preferences prefs = Preferences.userNodeForPackage(PhoneAccess.class);
    private final ReadOnlyBooleanWrapper on = new ReadOnlyBooleanWrapper(false);
    /** The server inside this app (no service). */
    private volatile ChatServer.Handle handle;
    private volatile Link link;
    private volatile boolean starting;

    /** On, on the FX thread. */
    ReadOnlyBooleanProperty onProperty() { return on.getReadOnlyProperty(); }

    /** How the phone reaches the chat while it is on, else null. */
    Link link() { return link; }

    /** Whether it was on when the app was last closed. */
    boolean wanted() { return prefs.getBoolean(PREF, false); }

    /**
     * The command the service runs: this app's launcher (jpackage sets its path), or null when the app
     * does not run from an installed bundle.
     */
    static List<String> serviceCommand() {
        String app = System.getProperty("jpackage.app-path");
        if (app == null || app.isBlank() || !java.nio.file.Files.isExecutable(java.nio.file.Path.of(app))) return null;
        return List.of(app, Launcher.PHONE_SERVICE);
    }

    /** Start in the background; {@code done} gets the link, {@code failed} the error (FX thread). */
    void start(Consumer<Link> done, Consumer<Exception> failed) {
        if (link != null) { done.accept(link); return; }
        if (starting) return;
        starting = true;
        Thread t = new Thread(() -> {
            try {
                List<String> command = serviceCommand();
                Link l = command != null && PhoneService.available() ? startService(command) : startHere();
                link = l;
                Platform.runLater(() -> {
                    starting = false;
                    on.set(true);
                    prefs.putBoolean(PREF, true);
                    done.accept(l);
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    starting = false;
                    on.set(false);
                    failed.accept(e);
                });
            }
        }, "aibrain-phone-start");
        t.setDaemon(true);
        t.start();
    }

    /** Enable and start the service, then wait until it listens (it says so in web-service.json). */
    private static Link startService(List<String> command) throws Exception {
        List<String> warnings = PhoneService.enable(command);
        long until = System.currentTimeMillis() + 25_000;
        PhoneService.State s;
        while ((s = PhoneService.state()) == null) {
            if (System.currentTimeMillis() > until)
                throw new IllegalStateException("Serviciul " + PhoneService.UNIT + " nu a pornit serverul. Ultimele linii din jurnal:\n"
                    + PhoneService.journal(12).strip());
            Thread.sleep(300);
        }
        List<String> notes = new java.util.ArrayList<>(s.notes());
        notes.add(0, "Rulează ca serviciu separat (" + PhoneService.UNIT + "): agenții de pe telefon continuă și dacă închizi"
            + " aplicația sau se închide sesiunea. Îl oprești de aici, cu butonul Telefon.");
        notes.addAll(warnings);
        PhoneService.State state = s;
        return new Link(s.https(), notes, state::pairingUrl, WebAccess.open());
    }

    private Link startHere() throws Exception {
        ChatServer.Handle h = ChatServer.startAuto(port(), log());
        handle = h;
        return new Link(h.https, h.notes, h::pairingUrl, h.access());
    }

    /**
     * Turn it off ({@code remember}: from the toggle), or the app closes ({@code !remember}): the service
     * keeps running then, the server inside this app stops (a turn it runs still finishes and is stored).
     */
    void stop(boolean remember) {
        ChatServer.Handle h = handle;
        handle = null;
        boolean service = remember && link != null && h == null;
        link = null;
        if (h != null) h.stop();
        on.set(false);
        if (remember) prefs.putBoolean(PREF, false);
        if (service) {
            // The service's agents get SIGTERM: their answers are stored as stopped.
            Thread t = new Thread(() -> {
                try {
                    PhoneService.disable();
                } catch (IOException e) {
                    System.err.println("aibrain: serviciul pentru telefon nu s-a oprit: " + e.getMessage());
                }
            }, "aibrain-phone-stop");
            t.setDaemon(true);
            t.start();
        }
    }

    /** 8765, or AIBRAIN_WEB_PORT (tests, or another tailscale serve target). */
    static int port() {
        try {
            String p = System.getenv("AIBRAIN_WEB_PORT");
            return p == null || p.isBlank() ? ChatServer.DEFAULT_PORT : Integer.parseInt(p.strip());
        } catch (NumberFormatException e) {
            return ChatServer.DEFAULT_PORT;
        }
    }

    /** Server log lines go to stderr, like the rest of the app's diagnostics. */
    private static PrintStream log() {
        return new PrintStream(new OutputStream() {
            @Override public void write(int b) { System.err.write(b); }
            @Override public void write(byte[] b, int off, int len) { System.err.write(b, off, len); }
        }, true, StandardCharsets.UTF_8);
    }
}
