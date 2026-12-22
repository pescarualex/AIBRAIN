package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ChatEngine.Route;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Line-based terminal chat between the user and the Claude Code / Codex CLIs, one
 * thread per project, stored in the AIBRAIN database. The chat itself is {@link ChatEngine}.
 *
 * <pre>
 *   @claude ...   only Claude Code answers
 *   @codex ...    only Codex answers
 *   @both ...     both answer in parallel, from the same history
 * </pre>
 */
public final class ChatMain {

    private static final String RULE = "────────────────────────────────────────";

    private final ChatEngine engine;
    private final PrintStream out;

    ChatMain(ChatEngine engine, PrintStream out) {
        this.engine = engine;
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        Path dir = Path.of("").toAbsolutePath();
        boolean migrateOnly = false, newSessions = false, serve = false, newToken = false, https = false, auto = false;
        Integer historyOnly = null;
        String bind = null, publicUrl = null, topic = "", routerMode = null, routeText = null;
        int port = ChatServer.DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--project", "--dir" -> {
                    if (i + 1 == args.length) {
                        System.err.println("Lipsește calea după " + args[i] + "\n" + USAGE);
                        System.exit(2);
                    }
                    dir = Path.of(args[++i]).toAbsolutePath();
                    if (!Files.isDirectory(dir)) {
                        System.err.println("Nu există directorul proiectului: " + dir);
                        System.exit(2);
                    }
                }
                case "--thread", "--topic" -> {
                    if (i + 1 == args.length || args[i + 1].isBlank()) {
                        System.err.println("Lipsește subiectul după " + args[i] + "\n" + USAGE);
                        System.exit(2);
                    }
                    topic = args[++i];
                }
                case "--migrate" -> migrateOnly = true;
                case "--serve" -> serve = true;
                case "--new-token" -> newToken = true;
                case "--https" -> https = true;
                case "--auto" -> auto = true;
                case "--url" -> {
                    if (i + 1 == args.length || !args[i + 1].matches("https?://\\S+")) {
                        System.err.println("--url cere o adresă http(s)://…\n" + USAGE);
                        System.exit(2);
                    }
                    publicUrl = args[++i];
                }
                case "--bind" -> {
                    if (i + 1 == args.length) {
                        System.err.println("Lipsește adresa după --bind\n" + USAGE);
                        System.exit(2);
                    }
                    bind = args[++i];
                }
                case "--port" -> {
                    port = i + 1 < args.length ? count(args[i + 1], -1) : -1;
                    if (port < 1 || port > 65535) {
                        System.err.println("--port cere un număr între 1 și 65535\n" + USAGE);
                        System.exit(2);
                    }
                    i++;
                }
                case "--new" -> newSessions = true;
                case "--route", "--router" -> {
                    if (i + 1 == args.length || args[i + 1].isBlank()) {
                        System.err.println(args[i] + " cere o valoare\n" + USAGE);
                        System.exit(2);
                    }
                    if (args[i].equals("--route")) routeText = args[++i];
                    else routerMode = args[++i];
                    if (routerMode != null && !routerMode.matches("off|shadow|adaptive|status")) {
                        System.err.println("--router cere off, shadow, adaptive sau status\n" + USAGE);
                        System.exit(2);
                    }
                }
                case "--history" -> {
                    historyOnly = i + 1 < args.length ? count(args[i + 1], -1) : -1;
                    if (historyOnly < 0) {
                        System.err.println("--history cere un număr pozitiv\n" + USAGE);
                        System.exit(2);
                    }
                    i++;
                }
                case "-h", "--help" -> {
                    out.println(USAGE);
                    return;
                }
                default -> {
                    System.err.println("Argument necunoscut: " + args[i] + "\n" + USAGE);
                    System.exit(2);
                }
            }
        }
        if (routeText != null) {
            // Offline preview: no database, no CLI.
            Router.Task task = Router.classify(routeText, false);
            for (String agent : ChatStore.AGENTS) out.println(describe(Router.decide(task, Router.catalog(agent))));
            return;
        }
        if (serve && auto) {
            ChatServer.serveAuto(port, out);
            return;
        }
        if (serve) {
            ChatServer.serve(bind, port, newToken, https, publicUrl, out);
            return;
        }
        if (migrateOnly) {
            Path db = ChatEngine.migrate();
            out.println("chat schema v" + ChatStore.SCHEMA_VERSION + " ok: " + db);
            return;
        }
        try (ChatEngine engine = ChatEngine.open(dir, topic)) {
            if (routerMode != null) {
                if (!routerMode.equals("status")) engine.setRouterMode(routerMode);
                out.println("router (" + engine.project() + "): " + engine.routerMode()
                    + " · " + engine.shadowRoutes().size() + " decizii în firul acesta");
                return;
            }
            ChatMain chat = new ChatMain(engine, out);
            if (historyOnly != null) {
                chat.printHistory(historyOnly);
                return;
            }
            chat.loop(newSessions, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
        }
    }

    static String describe(Router.Decision d) {
        Router.Step s = d.start();
        return d.provider() + ": " + (s == null ? d.action().name() : s.model() + (s.effort().isEmpty() ? "" : " " + s.effort()))
            + " · " + d.kind() + ", risc " + d.risk() + " · " + d.reason()
            + (d.needsApproval() ? " · cere aprobare" : "")
            + (d.excluded().isEmpty() ? "" : " · excluse: " + String.join("; ", d.excluded()));
    }

    static final String USAGE = """
        dual-cli [--project PATH] [--thread SUBIECT] [--new] [--history N] [--migrate]
        dual-cli --serve [--https [--url URL]] [--bind tailscale|ADRESĂ] [--port N] [--new-token]
        dual-cli --serve --auto [--port N]
        dual-cli --route "TEXT"                 ce model ar alege routerul (offline, fără apeluri)
        dual-cli [--project PATH] --router off|shadow|adaptive|status
                                                shadow: doar înregistrează alegerea; adaptive: sesiunile
                                                noi cu risc scăzut rulează pe modelul ales

          Pornește chatul pentru proiectul (repo-ul git) din directorul curent,
          sau din PATH cu --project. --thread SUBIECT: alt fir al proiectului, cu sesiunile
          și istoricul lui (creat dacă nu există); fără el, firul principal.
          @claude <mesaj>   răspunde doar Claude Code
          @codex <mesaj>    răspunde doar Codex
          @both <mesaj>     răspund amândoi, în paralel, din același istoric
          /new              sesiuni noi pentru Claude și Codex (firul rămâne; primesc
                            ultimele schimburi și memoria AIBRAIN); la pornire: --new
          /history [N]      ultimele N mesaje (implicit 20)
          /plan @agent MSG  mod plan: agentul doar propune (fără modificări), apoi îl aprobi
          /check [CMD|off]  comanda de verificare a proiectului (ex. ./gradlew test), rulată
                            în folderul firului după fiecare tur care schimbă fișiere
          !CMD              rulează CMD acum în folderul firului; rezultatul intră în fir
          /task [TASK-12 [risc=low|medium|high] [buget=200k|off] [obiectiv]|off]  task-ul DevTrack al firului;
                            peste buget (tokeni măsurați, fără cache citit) mesajele nu mai pleacă
          /accept /reject /reopen [TASK-12]      acceptarea ta (sau anularea ei)
          /human [TASK-12] MIN [motiv]           minutele tale active; /wait: așteptare la aprobare
          /defect [TASK-12] major [notă]         defect scăpat după acceptare
          /router [off|shadow|adaptive|preview MESAJ|status]  modul routerului; ce ar alege; lucrările și modelele lor
          /router continuari=N|off, /router buget=N  de câte ori și până la câți tokeni continuă singură o lucrare neterminată
          /kpi [zile]       indicatorii, separat pe Claude și Codex (implicit 30 de zile)
          /status           sesiunile agenților, istoricul livrat și consumul (context, tokeni, limite)
          /help, /quit
          O linie terminată cu \\ continuă pe linia următoare.

          --serve           chatul în browser (telefon), pentru toate proiectele cu fir;
                            ascultă pe Tailscale (tailscale0) sau, fără el, doar local;
                            intră doar contul tău Tailscale. Linkul de asociere (o singură
                            dată, 10 minute) și codul QR apar la pornire; Enter dă unul nou
          --https           în spatele `tailscale serve` (HTTPS pe numele MagicDNS, se poate
                            instala ca aplicație pe telefon, cu amprentă): ascultă doar local
          --auto            ca butonul „Telefon” din aplicație: HTTPS dacă `tailscale serve` trimite
                            la acest port, altfel pe interfața Tailscale (serviciul aibrain-phone)
          --bind ADRESĂ     doar localhost sau o adresă Tailscale (rețeaua locală, nu)
          --new-token       uită toate dispozitivele asociate (se asociază din nou)""";

    void loop(boolean startNew, BufferedReader in) throws Exception {
        int count = engine.count();
        out.println("AIBRAIN chat · " + engine.root().getFileName()
            + (engine.topic().isEmpty() ? "" : " · fir „" + engine.topic() + "”") + " (" + engine.project() + ") · "
            + count + " mesaje · /help");
        if (count > 0) printHistory(6);
        if (startNew) newSessions();
        StringBuilder pending = new StringBuilder();
        while (true) {
            out.print(pending.length() == 0 ? "> " : "… ");
            out.flush();
            String line = in.readLine();
            if (line == null) break;
            if (line.endsWith("\\")) {
                pending.append(line, 0, line.length() - 1).append('\n');
                continue;
            }
            pending.append(line);
            String input = pending.toString().strip();
            pending.setLength(0);
            if (input.isEmpty()) continue;
            // One bad command or a database error must not end the chat.
            try {
                if (!handle(input)) break;
            } catch (Exception e) {
                out.println(Style.error("Eroare: " + e.getMessage()));
            }
        }
    }

    /** One line of input; false ends the chat. */
    private boolean handle(String input) throws Exception {
        if (ChatEngine.isCommand(input)) {
            int before = engine.count();
            Entry line = engine.command(input);
            if (line == null) out.println("rulează: " + input.substring(1).strip() + " …");
            engine.awaitChecks();
            for (Entry e : engine.after(before)) printMessage(e);
            return true;
        }
        if (input.startsWith("/") && !input.startsWith("/plan")) return command(input);
        Route route = ChatEngine.parse(input);
        if (route == null) {
            out.println("Alege cine răspunde: @claude, @codex sau @both, urmat de mesaj.");
            return true;
        }
        engine.send(route, new ChatEngine.Listener() {
            @Override public void sent(Entry m) {
                List<String> names = route.recipients().stream().map(ChatMain::display).toList();
                out.println("[#" + m.seq() + "] trimis către " + String.join(" și ", names) + " · aștept răspunsul…");
            }
            @Override public void reply(Entry r) { printReply(r); }
        });
        // The check after a turn that changed files: its line, before the next prompt.
        int seen = engine.count();
        engine.awaitChecks();
        for (Entry e : engine.after(seen)) printMessage(e);
        return true;
    }

    static int count(String s, int fallback) {
        try {
            int n = Integer.parseInt(s.strip());
            return n > 0 ? n : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private boolean command(String input) throws Exception {
        String[] parts = input.split("\\s+");
        switch (parts[0]) {
            case "/quit", "/exit", "/q" -> { return false; }
            case "/history" -> printHistory(parts.length > 1 ? count(parts[1], 20) : 20);
            case "/new" -> newSessions();
            case "/status" -> {
                engine.status().forEach(s -> out.println(s.describe()));
                var usage = engine.usage();
                for (int i = 0; i < usage.size(); i++) out.println(UsageText.line(ChatStore.AGENTS.get(i), usage.get(i)));
            }
            case "/help" -> out.println(USAGE);
            default -> out.println("Comandă necunoscută. /help");
        }
        return true;
    }

    void printHistory(int n) throws Exception {
        for (Entry m : engine.last(n)) printMessage(m);
    }

    void newSessions() throws Exception {
        Entry marker = engine.newSessions();
        out.println("[#" + marker.seq() + "] — sesiune nouă — Claude și Codex pornesc sesiuni noi la următorul mesaj,"
            + " cu ultimele schimburi și memoria AIBRAIN a proiectului. Firul rămâne.");
    }

    private void printMessage(Entry m) {
        if (m.isSystem()) {
            out.println("[#" + m.seq() + "] " + m.text());
        } else if (m.isUser()) {
            out.println("[#" + m.seq() + "] tu → @" + (m.isBoth() ? "both" : m.recipients()) + ": " + m.text());
        } else {
            printReply(m);
        }
    }

    static String display(String agent) {
        return agent.equals("claude") ? "Claude" : "Codex";
    }

    /**
     * One answer as a single write, so the two answers of an {@code @both} turn never
     * interleave. Headers: Claude on dark red, Codex on dark blue; errors in bold red on
     * the default background. Every style is reset at the end of its header or error.
     */
    private synchronized void printReply(Entry r) {
        if (r.isSystem()) {       // work that goes on by itself says so in its own line
            out.println("[#" + r.seq() + "] " + r.text());
            return;
        }
        String header = " [#" + r.seq() + "] " + display(r.author()) + (r.ok() ? " · răspuns la #" : " · EȘUAT la #")
            + r.replyTo() + (r.note() == null ? "" : " · " + r.note()) + " ";
        StringBuilder b = new StringBuilder();
        b.append(Style.header(r.author(), header)).append('\n');
        b.append(r.ok() ? r.text() : Style.error("Eroare: " + r.text())).append('\n');
        b.append(RULE).append('\n');
        out.print(b);
        out.flush();
    }
}
