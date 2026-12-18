package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine.ThreadInfo;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Bounds;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Popup;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * The project picker of the Chat tab: a button with the open thread that drops a list with a search
 * field. Typing filters the list, the arrows and Enter pick, one click on a row opens it. The list
 * keeps its order while it is open: the threads' order (most recent first) is taken when it opens.
 */
final class ProjectPicker extends Button {

    private static final int ROWS = 14;
    private static final double ROW = 38;
    private final ObservableList<ThreadInfo> all = FXCollections.observableArrayList();
    private final ObservableList<ThreadInfo> shown = FXCollections.observableArrayList();
    private final FilteredList<ThreadInfo> filtered = new FilteredList<>(shown);
    private final TextField search = new TextField();
    private final ListView<ThreadInfo> list = new ListView<>(filtered);
    private final Popup popup = new Popup();
    private ThreadInfo value;
    private Consumer<ThreadInfo> onPick = t -> {};

    ProjectPicker() {
        getStyleClass().add("project-picker");
        setMnemonicParsing(false);
        setText("Alege un proiect  ▾");
        search.setPromptText("Caută proiectul…");
        search.getStyleClass().add("project-search");
        list.getStyleClass().add("project-list");
        list.setCellFactory(v -> new Row());
        list.setFixedCellSize(ROW);
        VBox box = new VBox(8, search, list);
        box.getStyleClass().add("project-popup");
        popup.getContent().add(box);
        popup.setAutoHide(true);
        popup.setHideOnEscape(true);
        setOnAction(e -> {
            if (popup.isShowing()) popup.hide();
            else show();
        });
        search.textProperty().addListener((o, a, t) -> {
            String[] words = t.toLowerCase(Locale.ROOT).strip().split("\\s+");
            filtered.setPredicate(i -> {
                String hay = (i.label() + " " + i.root()).toLowerCase(Locale.ROOT);
                for (String w : words) if (!hay.contains(w)) return false;
                return true;
            });
            list.getSelectionModel().selectFirst();
            fit();
        });
        // The arrows move in the list while the caret stays in the search field; Enter opens.
        search.addEventFilter(KeyEvent.KEY_PRESSED, k -> {
            var sel = list.getSelectionModel();
            if (k.getCode() == KeyCode.DOWN) {
                sel.select(Math.min(filtered.size() - 1, sel.getSelectedIndex() + 1));
                list.scrollTo(Math.max(0, sel.getSelectedIndex() - ROWS / 2));
                k.consume();
            } else if (k.getCode() == KeyCode.UP) {
                sel.select(Math.max(0, sel.getSelectedIndex() - 1));
                list.scrollTo(Math.max(0, sel.getSelectedIndex() - ROWS / 2));
                k.consume();
            } else if (k.getCode() == KeyCode.ENTER) {
                pick(sel.getSelectedItem());
                k.consume();
            }
        });
        list.setOnKeyPressed(k -> {
            if (k.getCode() == KeyCode.ENTER) pick(list.getSelectionModel().getSelectedItem());
        });
    }

    void onPick(Consumer<ThreadInfo> c) {
        onPick = c;
    }

    boolean isShowing() {
        return popup.isShowing();
    }

    ThreadInfo value() {
        return value;
    }

    /** The threads, most recent first; the open list keeps the order it had. */
    void items(List<ThreadInfo> threads) {
        all.setAll(threads);
        if (value != null) for (ThreadInfo t : threads) if (t.id() == value.id()) show(t);
    }

    List<ThreadInfo> items() {
        return all;
    }

    /** The thread shown on the button; nothing is opened. */
    void show(ThreadInfo t) {
        value = t;
        setText((t == null ? "Alege un proiect" : t.label()) + "  ▾");
        setTooltip(t == null ? null : new Tooltip(t.root() + "\n" + t.messages() + " mesaje"));
    }

    private void show() {
        if (all.isEmpty() || getScene() == null) return;
        // A popup is a window of its own: it gets the app's styles from here.
        popup.getContent().get(0).getStyleClass().add("project-popup");
        ((javafx.scene.Parent) popup.getContent().get(0)).getStylesheets().setAll(getScene().getStylesheets());
        shown.setAll(all);
        search.clear();
        filtered.setPredicate(null);
        int at = 0;
        if (value != null) for (int i = 0; i < shown.size(); i++) if (shown.get(i).id() == value.id()) at = i;
        list.getSelectionModel().select(at);
        list.scrollTo(Math.max(0, at - ROWS / 2));
        double width = Math.max(getWidth(), 460);
        list.setPrefWidth(width);
        fit();
        Bounds b = localToScreen(getBoundsInLocal());
        popup.show(this, b.getMinX(), b.getMaxY() + 4);
        search.requestFocus();
    }

    private void fit() {
        list.setPrefHeight(Math.max(1, Math.min(ROWS, filtered.size())) * ROW + 4);
    }

    private void pick(ThreadInfo t) {
        if (t == null) return;
        popup.hide();
        show(t);
        onPick.accept(t);
    }

    /** A row: the project (and topic), its messages and, for the open thread, a mark. */
    private final class Row extends ListCell<ThreadInfo> {
        private final Label name = new Label(), meta = new Label();
        private final HBox box;

        Row() {
            name.getStyleClass().add("project-name");
            meta.getStyleClass().add("project-meta");
            Region gap = new Region();
            HBox.setHgrow(gap, Priority.ALWAYS);
            box = new HBox(10, name, gap, meta);
            box.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            setOnMouseClicked(e -> {
                if (e.getButton() == MouseButton.PRIMARY && !isEmpty()) pick(getItem());
            });
        }

        @Override protected void updateItem(ThreadInfo t, boolean empty) {
            super.updateItem(t, empty);
            if (empty || t == null) {
                setGraphic(null);
                setTooltip(null);
                return;
            }
            boolean open = value != null && value.id() == t.id();
            name.setText((open ? "✓  " : "") + t.label());
            meta.setText(t.messages() + " mesaje");
            getStyleClass().remove("project-open");
            if (open) getStyleClass().add("project-open");
            setGraphic(box);
            setText(null);
            setTooltip(new Tooltip(t.root()));
        }
    }
}
