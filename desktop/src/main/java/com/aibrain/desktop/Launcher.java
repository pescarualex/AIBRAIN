package com.aibrain.desktop;

/**
 * Entry point for a classpath launch (the shaded fat jar and the jpackage bundle).
 *
 * <p>When a subclass of {@link javafx.application.Application} is launched as the main
 * class from the classpath (not the module path), the JVM aborts with "JavaFX runtime
 * components are missing". Routing {@code main} through this non-Application class avoids
 * that, so the fat jar and the native package start without the JavaFX module path.
 * {@code mvn javafx:run} keeps using {@link App} directly.
 *
 * <p>{@code --phone-service}: no window, only the web chat for the phone, as the systemd user
 * service the Chat tab's "Telefon" toggle installs ({@link PhoneAccess}). The bundle has no {@code java}
 * of its own, so the service runs this same launcher.
 */
public final class Launcher {

    public static final String PHONE_SERVICE = "--phone-service";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals(PHONE_SERVICE)) {
            System.setProperty("java.awt.headless", "true");
            var out = new java.io.PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8);
            // Not PhoneAccess.port(): that class is JavaFX's, and the service has no display.
            String p = System.getenv("AIBRAIN_WEB_PORT");
            int port = p == null || !p.strip().matches("\\d{1,5}") ? com.aibrain.chat.ChatServer.DEFAULT_PORT : Integer.parseInt(p.strip());
            com.aibrain.chat.MemoryIndexer.schedule();   // the memory kept up to date, once an hour
            com.aibrain.chat.ChatServer.serveAuto(port, out);
            return;
        }
        App.main(args);
    }

    private Launcher() {}
}
