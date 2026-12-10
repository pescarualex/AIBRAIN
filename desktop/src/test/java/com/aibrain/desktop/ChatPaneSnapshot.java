package com.aibrain.desktop;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.TextArea;
import javafx.scene.image.WritableImage;
import javafx.stage.Stage;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manual visual check, not a unit test: shows the Chat tab for a few seconds, sends one
 * message typed as "@target message" (-Dsnap.target: claude|codex|both), waits for the answers
 * and saves a PNG to -Dsnap.out; -Dsnap.draft leaves a draft in the message box. Run it with AIBRAIN_DB and the AIBRAIN_CHAT_*_BIN mocks set.
 */
public class ChatPaneSnapshot extends Application {

    @Override public void start(Stage stage) {
        ChatPane pane = new ChatPane(getHostServices(), new PhoneAccess());
        Scene scene = new Scene(pane, 1280, 860);
        scene.getStylesheets().add(App.class.getResource("style.css").toExternalForm());
        stage.setScene(scene);
        stage.setTitle("AIBRAIN chat snapshot");
        stage.show();
        AtomicInteger step = new AtomicInteger();
        javafx.animation.Timeline t = new javafx.animation.Timeline(new javafx.animation.KeyFrame(
            javafx.util.Duration.millis(500), e -> tick(stage, scene, pane, step.getAndIncrement())));
        t.setCycleCount(javafx.animation.Animation.INDEFINITE);
        t.play();
    }

    private void tick(Stage stage, Scene scene, ChatPane pane, int i) {
        String message = System.getProperty("snap.message", "");
        if (i == 4 && !message.isEmpty()) {
            String target = System.getProperty("snap.target", "both");
            ((TextArea) scene.getRoot().lookup(".text-area")).setText("@" + target + " " + message);
            ((Button) scene.getRoot().lookup(".send")).fire();
        }
        // Leave a half-typed draft in the box, to show the live recipient tag in the snapshot.
        String draft = System.getProperty("snap.draft");
        if (i == 7 && draft != null) ((TextArea) scene.getRoot().lookup(".text-area")).setText(draft.replace('_', ' '));
        // While waiting: the "working" dots must animate (their opacity changes between ticks).
        if (i >= 5 && i <= 7 && pane.isBusy()) {
            var web = (javafx.scene.web.WebView) scene.getRoot().lookup(".web-view");
            System.out.println("dots t" + i + ": " + web.getEngine().executeScript(
                "Array.from(document.querySelectorAll('.pending .dots i')).slice(0,3)"
                + ".map(function(d){return getComputedStyle(d).opacity.slice(0,4)}).join(' ')"));
        }
        // Wait for the answers, then a short settle for layout.
        if (i >= 8 && !pane.isBusy() || i > 120) {
            if (i < 200 && System.getProperty("snap.done") == null) {
                System.setProperty("snap.done", String.valueOf(i));
                return;
            }
            if (i < Integer.parseInt(System.getProperty("snap.done")) + 6) return;
            try {
                var web = (javafx.scene.web.WebView) scene.getRoot().lookup(".web-view");
                System.out.println("pending left: " + web.getEngine().executeScript("document.querySelectorAll('.pending').length")
                    + ", replies: " + web.getEngine().executeScript("document.querySelectorAll('.reply:not(.pending)').length")
                    + ", heads: " + web.getEngine().executeScript(
                        "Array.from(document.querySelectorAll('.head')).map(function(h){return h.textContent}).join(' | ')"));
                WritableImage img = scene.snapshot(null);
                int w = (int) img.getWidth(), h = (int) img.getHeight();
                var out = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                for (int y = 0; y < h; y++)
                    for (int x = 0; x < w; x++) out.setRGB(x, y, img.getPixelReader().getArgb(x, y));
                javax.imageio.ImageIO.write(out, "png",
                    new File(System.getProperty("snap.out", "chat-snapshot.png")));
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            pane.close();
            Platform.exit();
        }
    }

    public static void main(String[] args) { launch(args); }
}

/** Classpath entry point (a main class that extends Application needs the module path). */
class ChatPaneSnapshotMain {
    public static void main(String[] args) { javafx.application.Application.launch(ChatPaneSnapshot.class, args); }
}
