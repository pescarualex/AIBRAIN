package com.aibrain.desktop;

import com.aibrain.chat.ChatServer;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

/**
 * The web chat for the phone ({@link ChatServer}), run inside the desktop app: on/off from the Chat
 * tab, remembered between launches. It picks the way itself: HTTPS behind {@code tailscale serve}
 * when that is set up, else HTTP on the Tailscale interface; never another network.
 */
final class PhoneAccess {

    private static final String PREF = "phoneAccess";
    private final Preferences prefs = Preferences.userNodeForPackage(PhoneAccess.class);
    private final ReadOnlyBooleanWrapper on = new ReadOnlyBooleanWrapper(false);
    private volatile ChatServer.Handle handle;
    private volatile boolean starting;

    /** On, on the FX thread. */
    ReadOnlyBooleanProperty onProperty() { return on.getReadOnlyProperty(); }

    ChatServer.Handle handle() { return handle; }

    /** Whether it was on when the app was last closed. */
    boolean wanted() { return prefs.getBoolean(PREF, false); }

    /** Start in the background; {@code done} gets the handle, {@code failed} the error (FX thread). */
    void start(Consumer<ChatServer.Handle> done, Consumer<Exception> failed) {
        if (handle != null) { done.accept(handle); return; }
        if (starting) return;
        starting = true;
        Thread t = new Thread(() -> {
            try {
                ChatServer.Handle h = ChatServer.startAuto(port(), log());
                handle = h;
                Platform.runLater(() -> {
                    starting = false;
                    on.set(true);
                    prefs.putBoolean(PREF, true);
                    done.accept(h);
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

    /** Stop listening (a turn already running from the phone still finishes and is stored). */
    void stop(boolean remember) {
        ChatServer.Handle h = handle;
        handle = null;
        if (h != null) h.stop();
        on.set(false);
        if (remember) prefs.putBoolean(PREF, false);
    }

    /** Agents working on turns started from the phone in the thread of {@code root}. */
    List<ChatServer.Working> working(String root) {
        ChatServer.Handle h = handle;
        return h == null ? List.of() : h.working(root);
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
