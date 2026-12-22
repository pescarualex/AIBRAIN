package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine.AgentStatus;
import com.aibrain.chat.ChatEngine.AgentUsage;
import com.aibrain.chat.ChatEngine.Window;
import com.aibrain.chat.RouterCard;
import com.aibrain.chat.UsageText;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.List;

/**
 * Left panel of the Chat tab: per agent, the model, how full its session's context is, what the
 * session has used so far, and the plan limits where the CLI reports them (Codex does; Claude Code
 * does not in non-interactive mode). Values are from each agent's last turn in this thread.
 */
final class UsagePanel extends ScrollPane {

    private final VBox cards = new VBox(14);
    /** The memory's card, first: kept apart, it is redrawn on its own timer. */
    private final VBox memory = new VBox();
    private Runnable indexNow = () -> {};

    UsagePanel() {
        getStyleClass().add("usage-panel");
        setFitToWidth(true);
        setHbarPolicy(ScrollBarPolicy.NEVER);
        setPrefWidth(290);
        setMinWidth(250);
        cards.getStyleClass().add("usage-cards");
        Label title = new Label("Consum");
        title.getStyleClass().add("usage-title");
        VBox box = new VBox(14, title, memory, cards);
        box.getStyleClass().add("usage-box");
        setContent(box);
        // JavaFX moves ~40 px per wheel notch, slow for a long column: as far as in the thread beside it.
        addEventFilter(ScrollEvent.SCROLL, e -> {
            double hidden = box.getHeight() - getViewportBounds().getHeight();
            if (e.getDeltaY() == 0 || e.isControlDown() || hidden <= 0) return;
            setVvalue(Math.max(0, Math.min(1, getVvalue() - e.getDeltaY() * ChatPane.WHEEL_FACTOR / hidden)));
            e.consume();
        });
        show(java.util.Arrays.asList(null, null), List.of(), List.of(), List.of(), null);
    }

    void onIndexNow(Runnable r) {
        indexNow = r;
    }

    /** The memory's card: its state, figures and the button that indexes now. */
    void memory(com.aibrain.chat.MemoryIndexer.Card m) {
        VBox card = section("Memorie AIBRAIN", List.of(new RouterCard.Section("", m.rows())), "", m.state());
        card.getChildren().removeIf(n -> n instanceof Label l && l.getText().isEmpty());   // the unnamed section
        javafx.scene.control.Button now = new javafx.scene.control.Button(m.running() ? "Indexează…" : "Indexează acum");
        now.setDisable(m.running());
        now.getStyleClass().add("memory-index");
        now.setOnAction(e -> {
            now.setDisable(true);
            now.setText("Indexează…");
            indexNow.run();
        });
        card.getChildren().add(now);
        memory.getChildren().setAll(card);
    }

    /** usage and status in agent order: claude, codex; an entry may be null, as is {@code state} before a project opens. */
    void show(List<AgentUsage> usage, List<AgentStatus> status, List<RouterCard.Section> router,
              List<RouterCard.Section> journal, RouterCard.State state) {
        cards.getChildren().setAll(
            card("claude", usage.get(0), find(status, "claude")),
            card("codex", usage.get(1), find(status, "codex")), section("Router · " + RouterCard.DAYS + " de zile", router, "Niciun tur măsurat încă în acest proiect.", state));
        if (!journal.isEmpty()) cards.getChildren().add(section("Jurnalul firului", journal, "", null));
    }

    /** Under the agents' cards: the router's figures for the project, and the thread's journal. */
    private static VBox section(String heading, List<RouterCard.Section> sections, String empty, RouterCard.State state) {
        Label title = new Label(heading);
        title.getStyleClass().addAll("usage-name", "name-router");
        VBox card = new VBox(10, title);
        card.getStyleClass().add("usage-card");
        if (state != null) {
            Label is = new Label(state.title()), means = new Label(state.detail());
            is.getStyleClass().add(state.on() ? "router-on" : "router-off");
            means.getStyleClass().add("usage-dim");
            is.setWrapText(true);
            means.setWrapText(true);
            card.getChildren().add(new VBox(2, is, means));
        }
        if (sections.isEmpty()) {
            Label none = new Label(empty);
            none.getStyleClass().add("usage-dim");
            none.setWrapText(true);
            card.getChildren().add(none);
        }
        for (RouterCard.Section s : sections) {
            Label name = new Label(s.name());
            name.getStyleClass().addAll("usage-agent", "name-" + s.name().toLowerCase(java.util.Locale.ROOT).replace(' ', '-'));
            card.getChildren().add(name);
            for (RouterCard.Row r : s.rows()) {
                Label l = new Label(r.label()), v = new Label(r.value());
                l.getStyleClass().add("usage-label");
                v.getStyleClass().add("usage-text");
                l.setWrapText(true);
                v.setWrapText(true);
                Tooltip tip = new Tooltip(r.tip());
                tip.setWrapText(true);
                tip.setMaxWidth(340);
                l.setTooltip(tip);
                v.setTooltip(tip);
                card.getChildren().add(new VBox(2, l, v));
            }
        }
        return card;
    }

    private static AgentStatus find(List<AgentStatus> list, String agent) {
        for (AgentStatus s : list) if (s.agent().equals(agent)) return s;
        return null;
    }

    private VBox card(String agent, AgentUsage u, AgentStatus st) {
        Label av = new Label(agent.equals("claude") ? "C" : "X");
        av.getStyleClass().addAll("usage-avatar", "av-" + agent);
        Label name = new Label(ChatHtml.name(agent));
        name.getStyleClass().addAll("usage-name", "name-" + agent);
        String modelText = u != null && u.last() != null && u.last().model() != null ? u.last().model() : "";
        Label model = new Label(modelText);
        model.getStyleClass().add("usage-dim");
        model.setMinWidth(0);
        HBox head = new HBox(10, av, new VBox(0, name, model));
        head.setAlignment(Pos.CENTER_LEFT);

        VBox card = new VBox(10, head);
        card.getStyleClass().add("usage-card");

        if (st != null) {
            String s = st.sessionId() != null ? "sesiune activă"
                : st.deliveredSeq() > 0 ? "sesiune nouă la următorul mesaj" : "fără sesiune";
            Label session = new Label(s);
            session.getStyleClass().add("usage-dim");
            session.setTooltip(new Tooltip(st.describe()));
            card.getChildren().add(session);
        }
        if (u == null) {
            Label none = new Label("Niciun tur măsurat încă în acest fir.");
            none.getStyleClass().add("usage-dim");
            none.setWrapText(true);
            card.getChildren().add(none);
            return card;
        }

        // A turn of an older session (before /new) no longer describes the session the agent will use.
        boolean stale = st != null && (st.sessionId() == null || !st.sessionId().equals(u.sessionId()));
        double share = UsageText.contextShare(u);
        card.getChildren().add(meter("Context", stale ? "—" : UsageText.context(u), stale ? 0 : share, agent));
        if (stale) {
            Label hint = new Label("Valorile de mai jos sunt ale sesiunii anterioare.");
            hint.getStyleClass().add("usage-dim");
            hint.setWrapText(true);
            card.getChildren().add(hint);
        }
        Label totals = new Label(UsageText.session(u));
        totals.getStyleClass().add("usage-text");
        totals.setWrapText(true);
        if (u.sessionCost() > 0)
            totals.setTooltip(new Tooltip("Costul („≈ $”) e la prețul de listă al API-ului, raportat de Claude Code;\n"
                + "cu un abonament Claude nu se plătește separat."));
        Label totalsLabel = new Label("Sesiune");
        totalsLabel.getStyleClass().add("usage-label");
        card.getChildren().add(new VBox(2, totalsLabel, totals));

        var limits = u.last() == null ? null : u.last().limits();
        if (limits != null) {
            Label l = new Label("Limite plan" + (limits.plan() == null ? "" : " (" + limits.plan() + ")"));
            l.getStyleClass().add("usage-label");
            VBox lim = new VBox(8, l);
            for (Window w : new Window[]{limits.primary(), limits.secondary()}) {
                if (w == null) continue;
                String r = UsageText.resets(w);
                lim.getChildren().add(meter(UsageText.windowName(w), UsageText.percent(w),
                    w.usedPercent() == null ? null : w.usedPercent() / 100, "plan", r.isEmpty() ? null : "resetare " + r));
            }
            card.getChildren().add(lim);
        } else {
            Label l = new Label("Limite plan: neraportate la ultimul tur");
            l.getStyleClass().add("usage-dim");
            l.setTooltip(new Tooltip("CLI-ul nu a trimis limitele abonamentului (5 ore, săptămânal) la ultimul tur;\n"
                + "apar după următorul răspuns care le include."));
            card.getChildren().add(l);
        }
        return card;
    }

    private static VBox meter(String label, String value, double share, String kind) {
        return meter(label, value, share, kind, null);
    }

    /** A label, a value on the right, a bar (none when the share is not known) and an optional note under it; amber over 70%, red over 90%. */
    private static VBox meter(String label, String value, Double share, String kind, String note) {
        Label l = new Label(label);
        l.getStyleClass().add("usage-label");
        Label v = new Label(value);
        v.getStyleClass().add("usage-text");
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox row = new HBox(8, l, gap, v);
        row.setAlignment(Pos.BASELINE_LEFT);
        VBox box = new VBox(5, row);
        if (share != null) {
            ProgressBar bar = new ProgressBar(Math.max(0, share));
            bar.setMaxWidth(Double.MAX_VALUE);
            bar.getStyleClass().addAll("usage-bar", "bar-" + kind);
            if (share >= 0.9) bar.getStyleClass().add("bar-high");
            else if (share >= 0.7) bar.getStyleClass().add("bar-warn");
            box.getChildren().add(bar);
        }
        if (note != null) {
            Label n = new Label(note);
            n.getStyleClass().add("usage-dim");
            box.getChildren().add(n);
        }
        return box;
    }
}
