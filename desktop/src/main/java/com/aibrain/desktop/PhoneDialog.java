package com.aibrain.desktop;

import com.aibrain.chat.ChatServer;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

/** The QR code of the phone link, to scan from the screen; the link itself can be copied too. */
final class PhoneDialog {

    private static final int MODULE = 7;   // pixels per QR module

    static void show(Window owner, PhoneAccess.Link h) {
        Stage stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(Modality.NONE);
        stage.setTitle("AIBRAIN · telefon");

        Label title = new Label("Scanează cu telefonul");
        title.getStyleClass().add("phone-title");
        Label how = new Label(h.https()
            ? "Cu Tailscale pornit pe telefon. Se deschide în Chrome; din meniu → Instalează aplicația."
            : "Cu Tailscale pornit pe telefon. Se deschide în browser; rămâi autentificat după prima dată.");
        how.setWrapText(true);
        how.getStyleClass().add("phone-text");

        ImageView qr = new ImageView();
        TextField link = new TextField();
        link.setEditable(false);
        link.getStyleClass().add("phone-link");
        HBox.setHgrow(link, Priority.ALWAYS);
        // A one-time pairing link: a new one each time the dialog opens or "Link nou" is pressed.
        Runnable fresh = () -> {
            String url;
            try {
                url = h.pairingUrl();
            } catch (RuntimeException e) {
                how.setText("Linkul de asociere nu a putut fi făcut: " + e.getMessage());
                return;
            }
            link.setText(url);
            try {
                qr.setImage(image(ChatServer.qrModules(url)));
            } catch (Exception e) {
                how.setText("Codul QR nu a putut fi generat (" + e.getMessage() + "). Folosește linkul de mai jos.");
            }
        };
        fresh.run();
        Button copy = new Button("Copiază linkul");
        copy.setOnAction(e -> {
            ClipboardContent c = new ClipboardContent();
            c.putString(link.getText());
            Clipboard.getSystemClipboard().setContent(c);
            copy.setText("Copiat");
        });
        Button renew = new Button("Link nou");
        renew.setOnAction(e -> { fresh.run(); copy.setText("Copiază linkul"); });
        HBox linkRow = new HBox(8, link, copy, renew);
        linkRow.setAlignment(Pos.CENTER_LEFT);

        VBox notes = new VBox(4);
        for (String n : h.notes()) {
            Label l = new Label(n);
            l.setWrapText(true);
            l.getStyleClass().add(n.startsWith("Atenție") || n.startsWith("Pentru aplicație") || n.startsWith("Serviciul merge") ? "phone-warn" : "phone-dim");
            notes.getChildren().add(l);
        }
        Label secret = new Label("Linkul asociază un dispozitiv nou: merge o singură dată, "
            + com.aibrain.chat.WebAccess.PAIR_MINUTES + " minute. Nu-l trimite altcuiva.");
        secret.setWrapText(true);
        secret.getStyleClass().add("phone-dim");

        // The paired devices: a lost phone is revoked from here.
        Label devTitle = new Label("Dispozitive asociate");
        devTitle.getStyleClass().add("phone-title");
        VBox devList = new VBox(6);
        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            devList.getChildren().clear();
            try {
                var devices = h.access().devices();
                if (devices.isEmpty()) {
                    Label none = new Label("Niciunul încă.");
                    none.getStyleClass().add("phone-dim");
                    devList.getChildren().add(none);
                }
                java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm");
                for (var d : devices) {
                    String seen = java.time.Instant.ofEpochMilli(d.lastSeen()).atZone(java.time.ZoneId.systemDefault()).format(f);
                    Label l = new Label(d.name + "  ·  folosit " + seen + (h.https() ? (d.hasPasskey() ? "  ·  cu amprentă" : "  ·  fără amprentă") : ""));
                    l.setWrapText(true);
                    l.getStyleClass().add("phone-text");
                    Region g = new Region();
                    HBox.setHgrow(g, Priority.ALWAYS);
                    Button revoke = new Button("Revocă");
                    revoke.setOnAction(e -> {
                        try {
                            if (h.access().revoke(d.id)) h.access().audit(null, null, "revocat", d.name + " (din aplicația desktop)");
                        } catch (Exception ex) {
                            System.err.println("[desktop] revocarea a eșuat: " + ex);
                        }
                        refresh[0].run();
                    });
                    HBox row = new HBox(8, l, g, revoke);
                    row.setAlignment(Pos.CENTER_LEFT);
                    devList.getChildren().add(row);
                }
            } catch (Exception e) {
                Label err = new Label("Lista nu a putut fi citită: " + e.getMessage());
                err.getStyleClass().add("phone-warn");
                devList.getChildren().add(err);
            }
        };
        refresh[0].run();
        Button reload = new Button("Reîmprospătează");
        reload.setOnAction(e -> refresh[0].run());

        Button close = new Button("Închide");
        close.setDefaultButton(true);
        close.setOnAction(e -> stage.close());
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox buttons = new HBox(gap, close);

        HBox devHead = new HBox(8, devTitle, new Region(), reload);
        HBox.setHgrow(devHead.getChildren().get(1), Priority.ALWAYS);
        devHead.setAlignment(Pos.CENTER_LEFT);
        VBox root = new VBox(14, title, how, qr, linkRow, notes, secret, devHead, devList, buttons);
        root.setAlignment(Pos.TOP_CENTER);
        root.setPadding(new Insets(22));
        root.setPrefWidth(520);
        root.getStyleClass().add("phone-dialog");
        Scene scene = new Scene(root);
        if (owner != null && owner.getScene() != null) scene.getStylesheets().setAll(owner.getScene().getStylesheets());
        stage.setScene(scene);
        stage.setResizable(false);
        stage.show();
    }

    /** Dark modules on white, square pixels; the margin is already in the matrix. */
    static WritableImage image(boolean[][] modules) {
        int n = modules.length;
        WritableImage img = new WritableImage(n * MODULE, n * MODULE);
        PixelWriter w = img.getPixelWriter();
        for (int y = 0; y < n * MODULE; y++)
            for (int x = 0; x < n * MODULE; x++)
                w.setColor(x, y, modules[y / MODULE][x / MODULE] ? Color.BLACK : Color.WHITE);
        return img;
    }

    private PhoneDialog() {}
}
