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

    static void show(Window owner, ChatServer.Handle h) {
        Stage stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(Modality.NONE);
        stage.setTitle("AIBRAIN · telefon");

        Label title = new Label("Scanează cu telefonul");
        title.getStyleClass().add("phone-title");
        Label how = new Label(h.https
            ? "Cu Tailscale pornit pe telefon. Se deschide în Chrome; din meniu → Instalează aplicația."
            : "Cu Tailscale pornit pe telefon. Se deschide în browser; rămâi autentificat după prima dată.");
        how.setWrapText(true);
        how.getStyleClass().add("phone-text");

        ImageView qr = new ImageView();
        try {
            qr.setImage(image(ChatServer.qrModules(h.url)));
        } catch (Exception e) {
            how.setText("Codul QR nu a putut fi generat (" + e.getMessage() + "). Folosește linkul de mai jos.");
        }

        TextField link = new TextField(h.url);
        link.setEditable(false);
        link.getStyleClass().add("phone-link");
        HBox.setHgrow(link, Priority.ALWAYS);
        Button copy = new Button("Copiază linkul");
        copy.setOnAction(e -> {
            ClipboardContent c = new ClipboardContent();
            c.putString(h.url);
            Clipboard.getSystemClipboard().setContent(c);
            copy.setText("Copiat");
        });
        HBox linkRow = new HBox(8, link, copy);
        linkRow.setAlignment(Pos.CENTER_LEFT);

        VBox notes = new VBox(4);
        for (String n : h.notes) {
            Label l = new Label(n);
            l.setWrapText(true);
            l.getStyleClass().add(n.startsWith("Atenție") || n.startsWith("Pentru aplicație") ? "phone-warn" : "phone-dim");
            notes.getChildren().add(l);
        }
        Label secret = new Label("Linkul conține tokenul de acces: nu-l trimite altcuiva.");
        secret.getStyleClass().add("phone-dim");

        Button close = new Button("Închide");
        close.setDefaultButton(true);
        close.setOnAction(e -> stage.close());
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox buttons = new HBox(gap, close);

        VBox root = new VBox(14, title, how, qr, linkRow, notes, secret, buttons);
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
