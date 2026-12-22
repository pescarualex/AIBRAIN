package com.aibrain.chat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The router's figures under the usage cards (desktop and web): what a turn costs, what the cheaper
 * model does against the user's own on the same kind of work, and the sessions renewed by themselves.
 * Costs are list prices, so both providers read the same; a turn without figures is left out.
 */
public final class RouterCard {

    /** One figure; {@code tip} explains it. */
    public record Row(String label, String value, String tip) {}

    /** An agent's figures; none when it has no measured turn in the window. */
    public record Section(String name, List<Row> rows) {}

    /** Whether the router works in the project, in words, and what that means for the user. */
    public record State(boolean on, String title, String detail) {}

    static State state(ChatStore store, String project) throws Exception {
        boolean chosen = RouterShadow.chosen(store, project);
        return switch (RouterShadow.mode(store, project)) {
            case "adaptive" -> new State(true, chosen ? "Pornit (ales de tine)" : "Pornit implicit",
                "Alege singur modelul, ține jurnalul firului și începe sesiuni noi când e cazul. Îl oprești din Router → Manual.");
            case "shadow" -> new State(false, "Oprit: doar înregistrează (Shadow)",
                "Agenții merg pe modelul tău. Fără jurnal și fără sesiuni noi automate. Îl pornești din Router → Adaptiv.");
            default -> new State(false, chosen ? "Oprit de tine în acest proiect" : "Oprit",
                "Agenții merg pe modelul tău. Fără jurnal și fără sesiuni noi automate. Îl pornești din Router → Adaptiv.");
        };
    }

    public static final int DAYS = 30;
    /** Under this many lots on each side the difference says little. */
    private static final int ENOUGH = 5;

    /** USD per million tokens: new input, cache read, cache write, output. */
    private record Price(double input, double read, double write, double output) {}

    /**
     * API list prices, 2026-12-17: OpenAI's Codex pricing page (credits are these times 25) and Anthropic's
     * model table. Claude Code writes its cache for an hour: twice the input price.
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Map<String, Price> PRICES = Map.of(
        "luna", new Price(0.1, 0.01, 0.1, 0.5), "terra", new Price(1, 0.05, 1, 5),
        "sol", new Price(2, 0.10, 2, 10), "astra", new Price(8, 0.40, 8, 40),
        "haiku", new Price(0.1, 0.01, 0.2, 0.5), "sonnet", new Price(2, 0.10, 4, 10),
        "opus", new Price(4, 0.20, 8, 20), "fable", new Price(8, 0.20, 16, 40));

    /**
     * {total, share of cache reads in it} in USD at list prices, or null when it is not known. Each model of the turn at its
     * own price, where the CLI told them apart; else all of it at the price of the model seen to run.
     */
    static double[] cost(Map<String, Object> turn) {
        if (turn.get("input_uncached") == null || turn.get("output") == null) return null;
        Map<String, long[]> split = split(turn);
        if (split != null) {
            double[] sum = new double[2];
            for (var m : split.entrySet()) {
                long[] t = m.getValue();
                double[] c = cost(Map.of("model", m.getKey(), "input_uncached", t[0], "cache_read", t[1], "cache_write", t[2], "output", t[3]));
                if (c == null) return null;
                sum[0] += c[0];
                sum[1] += c[1];
            }
            return sum;
        }
        String model = (String) turn.get("model");
        if (model == null) return null;
        for (var p : PRICES.entrySet()) {
            if (!model.contains(p.getKey())) continue;
            double read = n(turn, "cache_read") * p.getValue().read() / 1e6;
            return new double[] {read + (n(turn, "input_uncached") * p.getValue().input() + n(turn, "cache_write") * p.getValue().write()
                + n(turn, "output") * p.getValue().output()) / 1e6, read};
        }
        return null;
    }

    /** The turn's tokens by model, when they add up to its figures. */
    private static Map<String, long[]> split(Map<String, Object> turn) {
        if (turn.get("models") == null) return null;
        try {
            Map<String, long[]> by = JSON.readValue((String) turn.get("models"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, long[]>>() {});
            String[] columns = {"input_uncached", "cache_read", "cache_write", "output"};
            for (int i = 0; i < columns.length; i++) {
                int at = i;
                if (by.values().stream().mapToLong(t -> t[at]).sum() != Math.round(n(turn, columns[i]))) return null;
            }
            return by;
        } catch (Exception e) {
            return null;
        }
    }

    private static double n(Map<String, Object> row, String column) {
        return row.get(column) == null ? 0 : ((Number) row.get(column)).doubleValue();
    }

    /** Lots of work on one side of the comparison. */
    private static final class Side {
        int lots, priced, pass, fail, good, bad;
        double cost;

        Double each() { return priced == 0 ? null : cost / priced; }

        String text() {
            return (each() == null ? "cost nemăsurat" : money(each()) + " pe lot")
                + (pass + fail == 0 ? "" : "\nteste: " + pass + (pass == 1 ? " trecut, " : " trecute, ") + fail + (fail == 1 ? " picat" : " picate"))
                + (good + bad == 0 ? "" : "\nreacțiile tale: " + good + (good == 1 ? " bună, " : " bune, ") + bad + (bad == 1 ? " rea" : " rele"));
        }
    }

    static List<Section> of(ChatStore store, String project, Instant now) throws Exception {
        var turns = store.rows("SELECT m.*, json_extract(r.json,'$.group') AS side, json_extract(r.json,'$.renewed') AS renewed "
            + "FROM chat_turn_metrics m LEFT JOIN chat_routes r USING(thread_id,seq,agent) WHERE m.project=? "
            + "AND m.outcome='ok' AND julianday(m.started_at)>=julianday(?) ORDER BY m.id",
            project, now.minus(Duration.ofDays(DAYS)).toString());
        boolean on = RouterShadow.mode(store, project).equals("adaptive");
        List<Section> out = new ArrayList<>();
        for (String agent : ChatStore.AGENTS) {
            var mine = turns.stream().filter(t -> agent.equals(t.get("agent"))).toList();
            int priced = 0, renewed = 0;
            double total = 0, read = 0, left = 0;
            Side cheap = new Side(), control = new Side();
            for (var t : mine) {
                double[] c = cost(t);
                if (c != null) {
                    priced++;
                    total += c[0];
                    read += c[1];
                }
                if (t.get("renewed") != null) {
                    renewed++;
                    left += n(t, "renewed");
                }
                Side s = "cheap".equals(t.get("side")) ? cheap : "control".equals(t.get("side")) ? control : null;
                if (s == null) continue;
                s.lots++;
                if (c != null) {
                    s.priced++;
                    s.cost += c[0];
                }
                if ("pass".equals(t.get("gate"))) s.pass++;
                if ("fail".equals(t.get("gate"))) s.fail++;
                if ("good".equals(t.get("feedback"))) s.good++;
                if ("bad".equals(t.get("feedback"))) s.bad++;
            }
            if (priced == 0 && cheap.lots + control.lots + renewed == 0) continue;
            List<Row> rows = new ArrayList<>();
            if (priced > 0)
                rows.add(new Row("Cost mediu pe tur", money(total / priced) + " · " + Math.round(total == 0 ? 0 : read / total * 100) + "% context recitit",
                    "La prețul de listă al API-ului, din tokenii măsurați în " + priced + " tururi; cu abonament nu se plătește separat."));
            Telemetry.Works w = Telemetry.works(store, project, agent, now.minus(Duration.ofDays(DAYS)));
            if (w.count() > 0)
                rows.add(new Row("Lucrări: " + w.count() + ", terminate " + w.completed(), (w.perCompleted() == null ? "cost indisponibil" : money(w.perCompleted()) + " pe lucrare terminată")
                    + (w.continuations() == 0 ? "" : "\ncontinuate automat de " + w.continuations() + " ori"),
                    "O lucrare ține cât toate tururile ei. Costul celor neterminate intră și el; terminată înseamnă spusă de agent și necontrazisă de verificare."));
            rows.add(new Row("Sesiuni noi automat", renewed == 0 ? on ? "niciuna încă" : "routerul e oprit"
                : renewed + " · cea veche avea în medie " + UsageText.tokens(Math.round(left / renewed)),
                "Când sesiunea trece de " + UsageText.tokens(RouterShadow.renewAt) + " tokeni și începe alt lot de lucru, agentul continuă într-una nouă, care pornește din jurnalul firului."));
            if (cheap.lots + control.lots == 0) {
                rows.add(new Row("Model mai ieftin", on ? "niciun lot încă" : "routerul e oprit", "Lucrul obișnuit coboară singur când routerul e pe adaptive și proiectul are teste."));
            } else {
                rows.add(new Row("Model mai ieftin: " + lots(cheap.lots), cheap.lots == 0 ? "—" : cheap.text(),
                    "Loturile de lucru duse de router pe un model mai ieftin decât al tău."));
                rows.add(new Row("Modelul tău, comparație: " + lots(control.lots), control.lots == 0 ? "—" : control.text(),
                    "Una din " + RouterShadow.CONTROL + " lucrări noi de același fel rămâne pe modelul tău, ca să se vadă diferența."));
                if (cheap.each() != null && control.each() != null && control.each() > 0) {
                    long diff = Math.round((cheap.each() / control.each() - 1) * 100);
                    rows.add(new Row("Diferența de cost pe lot", (diff > 0 ? "+" : diff < 0 ? "−" : "") + Math.abs(diff) + "%"
                        + (Math.min(cheap.priced, control.priced) < ENOUGH ? " · încă puține loturi" : ""),
                        "Modelul mai ieftin față de al tău. Minus înseamnă că e mai ieftin."));
                }
            }
            out.add(new Section(ThreadHtml.name(agent), rows));
        }
        return out;
    }

    private static String lots(int n) {
        return n + (n == 1 ? " lot" : " loturi");
    }

    private static String money(double usd) {
        return "≈ $" + String.format(Locale.ROOT, "%.2f", usd).replace('.', ',');
    }

    private RouterCard() {}
}
