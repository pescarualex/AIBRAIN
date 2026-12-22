package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.AgentStatus;
import com.aibrain.chat.ChatEngine.AgentUsage;
import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ChatEngine.Route;
import com.aibrain.chat.ChatEngine.ThreadInfo;
import com.aibrain.chat.ChatEngine.Window;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The chat in a browser (phone), served from this computer: the agents, projects and memory stay
 * here, the browser only sends messages and shows the thread.
 *
 * <p>Through the chat the agents can read and change files and run commands, so every request
 * passes these locks, in order:
 * <ol>
 *   <li>It reaches the server only over Tailscale (private network between the user's devices) or
 *       localhost: never another network, never through Funnel (the server refuses to start with
 *       Funnel on, and stops answering if it is turned on later).</li>
 *   <li>Its {@code Host} is one of this server's own names (no DNS rebinding).</li>
 *   <li>It comes from the owner's Tailscale account: the {@code Tailscale-User-Login} header that
 *       {@code tailscale serve} sets (it drops any the client sends), or {@code tailscale whois} of
 *       the peer's address on the Tailscale interface.</li>
 *   <li>It carries the cookie of a paired device ({@link WebAccess}): paired once through a
 *       one-time code in the QR link, revocable, forgotten after 30 days unused.</li>
 *   <li>Over HTTPS, the device has unlocked with its passkey (fingerprint) in the last hours.</li>
 * </ol>
 * Write actions are logged per device. Only threads that already exist can be opened, so a request
 * cannot point the agents at another directory.
 */
public final class ChatServer {

    public static final int DEFAULT_PORT = 8765;
    private static final ObjectMapper M = new ObjectMapper();
    private static final String COOKIE = "aibrain_d";
    private static final int MAX_BODY = 256 * 1024;
    private static final long WAIT_MS = 25_000;
    private static final int PAGE = 60;
    private static final long CHALLENGE_MS = TimeUnit.MINUTES.toMillis(3);

    /**
     * How requests reach the server. LOCAL: only from this computer (localhost), no proxy.
     * SERVE: HTTPS through {@code tailscale serve}, which names the account in a header.
     * TAILNET: plain HTTP on the Tailscale interface; the account comes from {@code tailscale whois}.
     */
    enum Mode { LOCAL, SERVE, TAILNET }

    /** A project thread opened by the server. */
    private static final class Project {
        final ChatEngine engine;

        Project(ChatEngine engine) { this.engine = engine; }
    }

    /** Who sent a request: the Tailscale account (null on LOCAL), the device's tailnet name, the address. */
    record Who(String login, String node, String address) {}

    /** A request refused before it reaches the chat. */
    private static final class Denied extends Exception {
        final String kind;
        final int status;
        Denied(String kind, int status, String message) {
            super(message);
            this.kind = kind;
            this.status = status;
        }
    }

    private final WebAccess access;
    private final Mode mode;
    private final Map<String, Project> projects = new ConcurrentHashMap<>();
    private final PrintStream log;
    /** Reached through HTTPS (tailscale serve): the cookie is marked Secure and a passkey is required. */
    private final boolean secure;
    /** The Host values this server answers to (lower case). */
    private final java.util.Set<String> hosts;
    /** The Tailscale accounts let in (SERVE and TAILNET). */
    private final java.util.Set<String> logins;
    /** The site of the passkeys (MagicDNS name) and the page origin; null without HTTPS. */
    private final String rpId, origin;
    private final long unlockMs;
    /** Set when Funnel is found on: every request is refused until it is off. */
    volatile String funnel;
    private final Map<String, String[]> whois = new ConcurrentHashMap<>();
    /** Pending passkey challenges by device id: {challenge, expiry}. */
    private final Map<String, String[]> challenges = new ConcurrentHashMap<>();
    /** The request in progress (device, account) for the audit log. */
    private final ThreadLocal<WebAccess.Device> currentDevice = new ThreadLocal<>();
    private final ThreadLocal<Who> currentWho = new ThreadLocal<>();
    private final ThreadLocal<Boolean> audited = new ThreadLocal<>();

    /** Phone notifications (set by start). */
    WebPush push;
    AutoCloseable unwatch = () -> { };

    ChatServer(WebAccess access, PrintStream log, Mode mode, java.util.Set<String> hosts, java.util.Set<String> logins,
               String rpId) {
        this.access = access;
        this.log = log;
        this.mode = mode;
        this.hosts = hosts;
        this.logins = logins;
        this.secure = mode == Mode.SERVE;
        this.rpId = mode == Mode.SERVE ? rpId : null;
        this.origin = this.rpId == null ? null : "https://" + this.rpId;
        this.unlockMs = TimeUnit.HOURS.toMillis(unlockHours());
    }

    /** How long an unlock with the passkey lasts: 12 hours, or AIBRAIN_WEB_UNLOCK_HOURS (1–168). */
    static int unlockHours() {
        try {
            int h = Integer.parseInt(System.getenv().getOrDefault("AIBRAIN_WEB_UNLOCK_HOURS", "12").strip());
            return Math.max(1, Math.min(168, h));
        } catch (NumberFormatException e) {
            return 12;
        }
    }

    // ---------------------------------------------------------------- start

    /** A running server: the link for the phone, how it is reached, and stop. */
    public static final class Handle {
        private final HttpServer http;
        private final java.util.concurrent.ExecutorService pool;
        private final java.util.concurrent.ScheduledExecutorService watch;
        private final ChatServer server;
        /** Where the phone opens the chat; {@link #pairingUrl()} adds a one-time code to it. */
        private final String base;
        /** Whether it is reached over HTTPS (tailscale serve): the phone can install it as an app. */
        public final boolean https;
        /** Romanian lines about how the phone reaches it. */
        public final List<String> notes = new ArrayList<>();
        public final String address;

        private Handle(HttpServer http, java.util.concurrent.ExecutorService pool,
                       java.util.concurrent.ScheduledExecutorService watch, ChatServer server, String base,
                       boolean https, String address) {
            this.http = http;
            this.pool = pool;
            this.watch = watch;
            this.server = server;
            this.base = base;
            this.https = https;
            this.address = address;
        }

        /**
         * A new link for pairing a device: what the QR code holds. Valid once, for
         * {@value WebAccess#PAIR_MINUTES} minutes.
         */
        public String pairingUrl() {
            return base + "/login?t=" + server.access.newPairingCode();
        }

        /** The paired devices and the audit log. */
        public WebAccess access() { return server.access; }

        /** Where the phone opens the chat, without a pairing code. */
        public String base() { return base; }

        /** Stop listening. A turn already running finishes and is stored. */
        public void stop() {
            http.stop(0);
            pool.shutdownNow();
            if (watch != null) watch.shutdownNow();
            try {
                server.unwatch.close();
            } catch (Exception ignore) {
                // nothing to undo
            }
        }
    }

    /**
     * Start listening.
     * {@code bind}: a localhost or Tailscale address, "tailscale", or null for Tailscale else localhost.
     * {@code https}: behind {@code tailscale serve} (HTTPS with a real certificate on the MagicDNS
     * name, which the phone can install as an app): listen on localhost only, link to that name.
     * {@code publicUrl}: with {@code https}, the address the phone uses when it is not the MagicDNS name.
     * {@code forgetDevices}: every paired device must pair again.
     */
    public static Handle start(String bind, int port, boolean forgetDevices, boolean https, String publicUrl,
                               PrintStream log) throws Exception {
        limitRequestTime();
        ChatEngine.migrate();
        WebAccess access = WebAccess.open();
        if (forgetDevices) {
            int n = access.revokeAll();
            access.audit(null, null, "toate revocate", n + " dispozitive (--new-token)");
            log.println("Toate dispozitivele asociate au fost uitate (" + n + "): asociază-le din nou cu un link nou.");
        }
        if (publicUrl != null && !https)
            throw new IllegalArgumentException("--url merge doar cu --https (în spatele tailscale serve)");
        String base = publicUrl == null ? null : publicUrl.replaceAll("/+$", "");
        String name = null;
        if (https) {
            if (bind == null) bind = "127.0.0.1";
            name = tailscaleName();
            if (base == null) {
                if (name == null)
                    throw new IllegalArgumentException("nu am aflat numele MagicDNS al acestui PC (tailscale status); "
                        + "Tailscale e pornit, cu MagicDNS activat?");
                base = "https://" + name;
            }
        }
        InetAddress addr = address(bind);
        if (https && !addr.isLoopbackAddress())
            throw new IllegalArgumentException("cu --https serverul ascultă doar local: tailscale serve îi aduce cererile");
        Mode mode = https ? Mode.SERVE : addr.isLoopbackAddress() ? Mode.LOCAL : Mode.TAILNET;
        java.util.Set<String> logins = java.util.Set.of();
        if (mode != Mode.LOCAL) {
            logins = allowedLogins();
            if (logins.isEmpty())
                throw new IllegalStateException("nu am aflat contul Tailscale al acestui PC (tailscale status): "
                    + "fără el nu pot verifica cine se conectează");
            String f = funnelOn();
            if (f != null)
                throw new IllegalStateException("Tailscale Funnel e pornit (" + f + "): chatul ar fi public pe internet. "
                    + "Oprește-l cu: sudo tailscale funnel reset");
            if (name == null) name = tailscaleName();
        }
        HttpServer http;
        try {
            http = HttpServer.create(new InetSocketAddress(addr, port), 0);
        } catch (java.net.BindException e) {
            throw new IllegalStateException("portul " + port + " e ocupat pe " + addr.getHostAddress()
                + ": serverul web rulează probabil deja (din terminal sau serviciul aibrain-web)");
        }
        int bound = http.getAddress().getPort();
        String host = addr.getHostAddress();
        if (base == null) base = "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + bound;
        java.util.Set<String> hosts = new java.util.HashSet<>();
        for (String local : List.of("127.0.0.1", "localhost", "[::1]")) hosts.add(local + ":" + bound);
        java.net.URI b = java.net.URI.create(base);
        String bh = b.getHost().toLowerCase(java.util.Locale.ROOT);
        hosts.add(b.getPort() < 0 ? bh : bh + ":" + b.getPort());
        if (b.getPort() < 0) hosts.add(bh + (base.startsWith("https://") ? ":443" : ":80"));
        if (mode == Mode.TAILNET && name != null) {
            hosts.add(name.toLowerCase(java.util.Locale.ROOT) + ":" + bound);
            hosts.add(name.toLowerCase(java.util.Locale.ROOT).split("\\.")[0] + ":" + bound);
        }
        ChatServer server = new ChatServer(access, log, mode, java.util.Set.copyOf(hosts), logins,
            mode == Mode.SERVE ? bh : null);
        try {
            server.push = new WebPush(stateDir(), log);
        } catch (Exception e) {
            // A broken key file must not keep the chat from starting: only notifications are off.
            log.println("[web] notificările nu sunt disponibile: " + e);
        }
        WebPush push = server.push;
        // Every answer, from this process or another (the desktop app, a terminal, the phone service): the
        // database says, so the phone hears of a turn started anywhere.
        if (push != null) server.unwatch = pushAnswers(push, log);
        http.createContext("/", server::handle);
        // The JDK server reads each request on a pool thread: a client that never finishes its request
        // (slowloris) holds one. Many threads (idle ones end) and a time limit on reading a request
        // (sun.net.httpserver.maxReqTime, see limitRequestTime) keep
        // a few stuck connections from locking the owner out; long polls hold a thread too.
        var pool = new java.util.concurrent.ThreadPoolExecutor(128, 128, 30, TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(r, "aibrain-web");
                t.setDaemon(true);
                return t;
            });
        pool.allowCoreThreadTimeOut(true);
        http.setExecutor(pool);
        // Funnel turned on while the server runs: refuse everything until it is off again.
        java.util.concurrent.ScheduledExecutorService watch = null;
        if (mode != Mode.LOCAL) {
            watch = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "aibrain-web-funnel");
                t.setDaemon(true);
                return t;
            });
            watch.scheduleWithFixedDelay(() -> {
                String f = funnelOn();
                if (f != null && server.funnel == null) {
                    log.println("[web] Tailscale Funnel a fost pornit (" + f + "): refuz toate cererile până e oprit");
                    access.refused("funnel", null, f);
                }
                server.funnel = f;
            }, 30, 30, TimeUnit.SECONDS);
        }
        http.start();

        Handle h = new Handle(http, pool, watch, server, base, mode == Mode.SERVE, host + ":" + bound);
        if (mode == Mode.SERVE) {
            h.notes.add("HTTPS prin tailscale serve: " + base + " (doar în rețeaua ta Tailscale, doar contul "
                + String.join(", ", logins) + ").");
            if (!servesPort(bound))
                h.notes.add("Atenție: tailscale serve nu trimite încă la portul " + bound
                    + ". Rulează o dată: sudo tailscale serve --bg " + bound);
            h.notes.add("Pe telefon, din Chrome: meniu → Instalează aplicația. La prima deschidere îl protejezi cu amprenta.");
        } else if (mode == Mode.LOCAL) {
            h.notes.add("Doar pe acest calculator (localhost): nu am găsit interfața Tailscale (tailscale0).");
            h.notes.add("Pentru telefon: instalează Tailscale pe PC și pe telefon, apoi repornește serverul.");
        } else {
            h.notes.add("Prin Tailscale: telefonul trebuie să fie în aceeași rețea Tailscale (aplicația pornită), "
                + "pe contul " + String.join(", ", logins) + ".");
            h.notes.add("Atenție: fără HTTPS nu se poate cere amprenta pe telefon.");
        }
        h.notes.add("Linkul de asociere merge o singură dată, " + WebAccess.PAIR_MINUTES + " minute.");
        return h;
    }

    /**
     * A request (line, headers, body) must arrive within 10 seconds, else its connection is closed. The
     * JDK reads these properties once, when its server classes load: this runs before the first
     * HttpServer is made, and keeps a value given on the command line.
     */
    static void limitRequestTime() {
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null)
            System.setProperty("sun.net.httpserver.maxReqTime", "10");
    }

    /**
     * The best way for the phone, for the desktop toggle: HTTPS behind {@code tailscale serve} when it
     * forwards to this port, else plain HTTP on the Tailscale interface; never another network.
     */
    public static Handle startAuto(int port, PrintStream log) throws Exception {
        String name = tailscaleName();
        if (name != null && servesPort(port)) return start(null, port, false, true, null, log);
        if (interfaceAddress("tailscale0") == null)
            throw new IllegalStateException("Tailscale nu rulează pe acest PC (nu există interfața tailscale0). "
                + "Pornește-l cu: sudo tailscale up");
        Handle h = start("tailscale", port, false, false, null, log);
        if (name != null)
            h.notes.add("Pentru aplicație instalabilă pe telefon (HTTPS, cu amprentă): rulează o dată sudo tailscale serve --bg "
                + port + ", apoi pornește din nou accesul.");
        return h;
    }

    /** How often the database is looked at for answers to announce on the phone. */
    static final long PUSH_EVERY_MS = 2000;

    /** Send a phone notification for each agent answer stored from now on; close the result to stop. */
    private static AutoCloseable pushAnswers(WebPush push, PrintStream log) {
        ChatEngine.AnswerFeed feed;
        try {
            feed = new ChatEngine.AnswerFeed();
        } catch (Exception e) {
            log.println("[web] notificările pentru răspunsuri nu pornesc: " + e);
            return () -> { };
        }
        var tick = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "aibrain-web-push");
            t.setDaemon(true);
            return t;
        });
        tick.scheduleWithFixedDelay(() -> {
            try {
                for (ChatEngine.Answer a : feed.next()) {
                    String who = a.agent().equals("codex") ? "Codex" : "Claude";
                    String text = a.text() == null ? "" : a.text().strip().replaceAll("\\s+", " ");
                    if (text.length() > 160) text = text.substring(0, 159) + "…";
                    String what = a.ok() ? " a terminat" : text.startsWith("Întrerupt") ? ": tură întreruptă" : " a eșuat";
                    push.notifyAll(who + what + " · " + a.label(), "#" + a.seq() + (text.isEmpty() ? "" : " · " + text),
                        "aibrain-" + a.thread() + "-" + a.agent(), a.root(), a.topic());
                }
            } catch (Exception e) {
                // the database is busy: next time
            }
        }, PUSH_EVERY_MS, PUSH_EVERY_MS, TimeUnit.MILLISECONDS);
        return () -> {
            tick.shutdownNow();
            feed.close();
        };
    }

    /** The terminal server ({@code dual-cli --serve}): start, print the link and QR code, run until Ctrl+C. */
    public static void serve(String bind, int port, boolean newToken, boolean https, String publicUrl,
                             PrintStream out) throws Exception {
        serve(start(bind, port, newToken, https, publicUrl, out), out);
    }

    /**
     * The phone service ({@code dual-cli --serve --auto}, or the app's launcher with
     * {@code --phone-service}): the way the desktop toggle picks (HTTPS behind tailscale serve when set
     * up, else the Tailscale interface), run until stopped.
     */
    public static void serveAuto(int port, PrintStream out) throws Exception {
        serve(startAuto(port, out), out);
    }

    private static void serve(Handle h, PrintStream out) throws Exception {
        PhoneService.announce(h);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            ChatEngine.cancel();   // no agent keeps running without the server
            h.stop();
        }));
        out.println("AIBRAIN web chat · ascult pe " + h.address);
        h.notes.forEach(out::println);
        out.println();
        printPairing(h, out);
        out.println("Enter: un link nou de asociere · dispozitivele asociate: în pagină, 🔐 · toate uitate: --new-token"
            + " · oprire: Ctrl+C");
        // Each Enter prints a fresh one-time link (the last one expires after a few minutes).
        Thread keys = new Thread(() -> {
            try {
                var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8));
                while (in.readLine() != null) printPairing(h, out);
            } catch (IOException ignored) {
                // no terminal: one link at start is all
            }
        }, "aibrain-web-keys");
        keys.setDaemon(true);
        keys.start();
        Thread.currentThread().join();
    }

    private static void printPairing(Handle h, PrintStream out) {
        String url = h.pairingUrl();
        out.println("Deschide pe telefon (o singură dată, în " + WebAccess.PAIR_MINUTES + " minute; apoi rămâi asociat):");
        out.println(url);
        out.println();
        try {
            out.print(qr(url));
        } catch (Exception e) {
            out.println("(codul QR nu a putut fi generat: " + e.getMessage() + ")");
        }
    }

    private static String tailscaleBin() {
        String b = System.getenv("AIBRAIN_TAILSCALE_BIN");
        return b == null || b.isBlank() ? "tailscale" : b;
    }

    /** Output of a short tailscale command, or null when it is missing or fails. */
    private static String tailscale(String... args) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(tailscaleBin());
            cmd.addAll(List.of(args));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) return null;
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** This machine's MagicDNS name ("pc.tailnet.ts.net"), or null. */
    static String tailscaleName() {
        String json = tailscale("status", "--json");
        if (json == null) return null;
        try {
            String name = M.readTree(json).path("Self").path("DNSName").asText("").replaceAll("\\.$", "");
            return name.isBlank() ? null : name;
        } catch (Exception e) {
            return null;
        }
    }

    /** Whether {@code tailscale serve} forwards to this port on localhost. */
    static boolean servesPort(int port) {
        String status = tailscale("serve", "status");
        return status != null && (status.contains("127.0.0.1:" + port) || status.contains("localhost:" + port));
    }

    /**
     * The Tailscale accounts let in: the account this PC is logged in with, plus any listed in
     * AIBRAIN_WEB_LOGINS (comma-separated). Empty when Tailscale does not answer.
     */
    static java.util.Set<String> allowedLogins() {
        java.util.Set<String> out = new java.util.TreeSet<>();
        String json = tailscale("status", "--json");
        if (json != null) {
            try {
                JsonNode root = M.readTree(json);
                String id = root.path("Self").path("UserID").asText("");
                String login = root.path("User").path(id).path("LoginName").asText("");
                if (!login.isBlank()) out.add(login.toLowerCase(java.util.Locale.ROOT));
            } catch (Exception ignore) {
                // unreadable status: nobody from Tailscale
            }
        }
        if (out.isEmpty()) return out;   // the extra accounts only along with the owner's
        for (String extra : System.getenv().getOrDefault("AIBRAIN_WEB_LOGINS", "").split(","))
            if (!extra.isBlank()) out.add(extra.strip().toLowerCase(java.util.Locale.ROOT));
        return out;
    }

    /** Where Funnel (public internet access) is on for this PC ("host:443"), or null when it is off. */
    static String funnelOn() {
        String json = tailscale("serve", "status", "--json");
        if (json == null || json.isBlank()) return null;
        try {
            List<String> on = new ArrayList<>();
            M.readTree(json).path("AllowFunnel").fields().forEachRemaining(e -> {
                if (e.getValue().asBoolean(false)) on.add(e.getKey());
            });
            return on.isEmpty() ? null : String.join(", ", on);
        } catch (Exception e) {
            return null;
        }
    }

    /** The account and device behind a Tailscale address: {login, node, tagged}, cached for a minute. */
    private String[] whois(String ip) {
        String[] cached = whois.get(ip);
        long now = System.currentTimeMillis();
        if (cached != null && Long.parseLong(cached[3]) > now) return cached;
        String login = "", node = "", tagged = "";
        String json = tailscale("whois", "--json", ip);
        if (json != null) {
            try {
                JsonNode r = M.readTree(json);
                login = r.path("UserProfile").path("LoginName").asText("").toLowerCase(java.util.Locale.ROOT);
                node = r.path("Node").path("ComputedName").asText("");
                if (node.isEmpty()) node = r.path("Node").path("Name").asText("").replaceAll("\\..*", "");
                tagged = r.path("Node").path("Tags").isArray() && r.path("Node").path("Tags").size() > 0 ? "1" : "";
            } catch (Exception ignore) {
                // unknown peer
            }
        }
        String[] out = {login, node, tagged, String.valueOf(now + 60_000)};
        if (whois.size() > 1000) whois.clear();
        whois.put(ip, out);
        return out;
    }

    /** ~/.aibrain, or the folder of AIBRAIN_WEB_TOKEN_FILE (tests): devices, audit log, push keys. */
    static Path stateDir() {
        String override = System.getenv("AIBRAIN_WEB_TOKEN_FILE");
        if (override != null && !override.isBlank()) return Path.of(override).toAbsolutePath().getParent();
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".aibrain");
    }

    /**
     * Where to listen: localhost or the Tailscale interface, never another network ({@code --bind lan}
     * and addresses like 0.0.0.0 are refused: anyone on that network would reach the agents).
     */
    static InetAddress address(String bind) throws Exception {
        if (bind == null || bind.equals("tailscale")) {
            InetAddress ts = interfaceAddress("tailscale0");
            if (ts != null) return ts;
            if (bind != null) throw new IllegalArgumentException("nu există interfața tailscale0 (Tailscale pornit?)");
            return InetAddress.getLoopbackAddress();
        }
        if (bind.equals("lan"))
            throw new IllegalArgumentException("--bind lan nu mai există: rețeaua locală nu e sigură pentru agenți. "
                + "Folosește Tailscale (implicit) sau --https");
        InetAddress a = InetAddress.getByName(bind);
        if (!a.isLoopbackAddress() && !isTailscale(a))
            throw new IllegalArgumentException("--bind acceptă doar localhost sau o adresă Tailscale (100.64.0.0/10), nu "
                + a.getHostAddress());
        return a;
    }

    private static InetAddress interfaceAddress(String name) throws Exception {
        NetworkInterface ni = NetworkInterface.getByName(name);
        if (ni == null || !ni.isUp()) return null;
        for (InetAddress a : Collections.list(ni.getInetAddresses()))
            if (a instanceof Inet4Address) return a;
        return null;
    }

    /** Tailscale hands out addresses in 100.64.0.0/10 and fd7a:115c:a1e0::/48. */
    static boolean isTailscale(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 16)
            return (b[0] & 0xff) == 0xfd && (b[1] & 0xff) == 0x7a && (b[2] & 0xff) == 0x11 && (b[3] & 0xff) == 0x5c
                && (b[4] & 0xff) == 0xa1 && (b[5] & 0xff) == 0xe0;
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
    }

    /** The QR code of {@code text}: true = dark module, with a 2-module light margin. */
    public static boolean[][] qrModules(String text) throws Exception {
        BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
            Map.of(EncodeHintType.MARGIN, 2));
        boolean[][] out = new boolean[m.getHeight()][m.getWidth()];
        for (int y = 0; y < m.getHeight(); y++)
            for (int x = 0; x < m.getWidth(); x++) out[y][x] = m.get(x, y);
        return out;
    }

    /** The link as a QR code in the terminal, two modules per character row. */
    static String qr(String text) throws Exception {
        boolean[][] m = qrModules(text);
        StringBuilder b = new StringBuilder();
        for (int y = 0; y < m.length; y += 2) {
            // White on black: a light background with dark modules, on dark and light terminals alike.
            b.append("\u001b[97;40m");
            for (int x = 0; x < m[y].length; x++) {
                boolean top = m[y][x], bottom = y + 1 < m.length && m[y + 1][x];
                b.append(top ? (bottom ? ' ' : '▄') : (bottom ? '▀' : '█'));
            }
            b.append("\u001b[0m\n");
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- requests

    void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            String method = x.getRequestMethod();
            Who who;
            try {
                who = gate(x);
            } catch (Denied d) {
                access.refused(d.kind, remote(x), d.getMessage());
                log.println("[web] refuzat (" + d.kind + ") de la " + remote(x) + ": " + d.getMessage());
                if (path.startsWith("/api/")) json(x, d.status, error(d.getMessage()));
                else html(x, d.status, notice("Acces refuzat", d.getMessage()));
                return;
            }
            if (path.equals("/manifest.webmanifest")) { resource(x, "manifest.webmanifest", "application/manifest+json"); return; }
            if (path.equals("/icon.svg")) { resource(x, "icon.svg", "image/svg+xml"); return; }
            // The service worker that shows notifications (static, nothing private in it).
            if (path.equals("/sw.js")) { resource(x, "sw.js", "text/javascript; charset=utf-8"); return; }
            if (path.equals("/icon-192.png") || path.equals("/icon-512.png")) {
                send(x, 200, "image/png", bytes(path.substring(1)));
                return;
            }
            if (path.equals("/login") && method.equals("GET")) { login(x, who); return; }
            WebAccess.Device device = access.device(cookie(x));
            if (device == null) {
                if (path.startsWith("/api/")) json(x, 401, error("neautentificat: asociază dispozitivul cu linkul (codul QR) de pe PC"));
                else html(x, 401, NO_TOKEN);
                return;
            }
            currentDevice.set(device);
            currentWho.set(who);
            audited.set(false);
            try {
                // Over HTTPS a device works only after unlocking with its passkey (fingerprint).
                if (secure && !(device.hasPasskey() && device.unlocked(System.currentTimeMillis()))) {
                    locked(x, method + " " + path, device);
                    return;
                }
                switch (method + " " + path) {
                    case "GET /" -> page(x);
                    case "GET /app.js" -> resource(x, "app.js", "text/javascript; charset=utf-8");
                    case "GET /thread.js" -> resource(x, "thread.js", "text/javascript; charset=utf-8");
                    case "GET /unlock" -> redirect(x, "/");
                    case "GET /unlock.js" -> resource(x, "unlock.js", "text/javascript; charset=utf-8");
                    case "GET /api/threads" -> threads(x);
                    case "GET /api/thread" -> thread(x);
                    case "GET /api/older" -> older(x);
                    case "POST /api/send" -> send(x);
                    case "POST /api/new" -> newSessions(x);
                    case "POST /api/index" -> {
                        did("indexare", null, null);
                        ObjectNode o = M.createObjectNode();
                        o.put("message", MemoryIndexer.start());
                        json(x, 200, o);
                    }
                    case "POST /api/stop" -> stop(x);
                    case "POST /api/unqueue" -> unqueue(x);
                    case "POST /api/rewind" -> rewind(x);
                    case "GET /api/diff" -> diff(x);
                    case "POST /api/topic" -> newTopic(x);
                    case "GET /api/branch" -> branch(x);
                    case "POST /api/commit" -> gitAction(x, "commit");
                    case "POST /api/update" -> gitAction(x, "update");
                    case "POST /api/merge" -> gitAction(x, "merge");
                    case "GET /api/push" -> pushInfo(x);
                    case "POST /api/push/subscribe" -> pushSubscribe(x);
                    case "POST /api/push/unsubscribe" -> pushUnsubscribe(x);
                    case "POST /api/push/test" -> pushTest(x);
                    case "POST /api/revert" -> revert(x);
                    case "GET /api/devices" -> devices(x, device);
                    case "POST /api/devices/revoke" -> revokeDevice(x, device);
                    case "POST /api/lock" -> lock(x, device);
                    case "GET /api/passkey", "POST /api/passkey/register", "POST /api/passkey/unlock" -> {
                        if (!secure) throw new BadRequest(404, "passkey doar prin HTTPS (--https)");
                        locked(x, method + " " + path, device);
                    }
                    default -> json(x, 404, error("nu există: " + method + " " + path));
                }
                // A write that named nothing more specific still leaves a line.
                if (method.equals("POST") && !Boolean.TRUE.equals(audited.get())) did(path, null, null);
            } finally {
                currentDevice.remove();
                currentWho.remove();
                audited.remove();
            }
        } catch (BadRequest e) {
            json(x, e.status, error(e.getMessage()));
        } catch (Exception e) {
            log.println("[web] eroare: " + e);
            json(x, 500, error(String.valueOf(e.getMessage())));
        } finally {
            x.close();
        }
    }

    private static final class BadRequest extends Exception {
        final int status;
        BadRequest(int status, String message) { super(message); this.status = status; }
    }

    /**
     * The locks before any page: this server's own Host, no Funnel, the owner's Tailscale account.
     * Returns who sent the request.
     */
    private Who gate(HttpExchange x) throws Denied {
        String host = x.getRequestHeaders().getFirst("Host");
        host = host == null ? "" : host.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("\\.(?=$|:)", "")
            .replaceAll("[\\p{Cntrl}\\s]", "?");   // no terminal escapes in the log lines below
        if (!hosts.contains(host)) throw new Denied("host", 421, "adresă necunoscută: " + host);
        if (funnel != null) throw new Denied("funnel", 503, "Tailscale Funnel e pornit pe acest PC: chatul nu răspunde până nu e oprit");
        var h = x.getRequestHeaders();
        if (h.containsKey("Tailscale-Funnel-Request")) throw new Denied("funnel", 403, "cerere venită prin Funnel (internet)");
        String ip = remote(x);
        switch (mode) {
            case LOCAL -> {
                // Only from this PC, directly: a proxy in front (tailscale serve, another) would let others in.
                for (String proxy : List.of("Tailscale-User-Login", "X-Forwarded-For", "Forwarded", "X-Forwarded-Host"))
                    if (h.containsKey(proxy))
                        throw new Denied("proxy", 403, "serverul local nu primește cereri prin proxy; pornește-l cu --https");
                return new Who(null, "acest PC", ip);
            }
            case SERVE -> {
                if (!x.getRemoteAddress().getAddress().isLoopbackAddress())
                    throw new Denied("adresă", 403, "cererea nu vine prin tailscale serve");
                String login = h.getFirst("Tailscale-User-Login");
                if (login == null || login.isBlank())
                    throw new Denied("identitate", 403, "cererea nu are contul Tailscale (nu vine prin tailscale serve, "
                        + "sau vine de la un dispozitiv cu etichetă)");
                login = login.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("\\p{Cntrl}", "?");
                if (!logins.contains(login)) throw new Denied("cont", 403, "contul Tailscale " + login + " nu are acces");
                // The device's tailnet name, for the device list: tailscale serve puts the peer's address here.
                String node = "";
                String fwd = h.getFirst("X-Forwarded-For");
                if (fwd != null) {
                    String peer = fwd.split(",")[fwd.split(",").length - 1].strip();
                    try {
                        if (isTailscale(InetAddress.getByName(peer))) {
                            String[] w = whois(peer);
                            if (w[0].equals(login)) node = w[1];
                        }
                    } catch (Exception ignore) {
                        // not an address: no name
                    }
                }
                return new Who(login, node, fwd == null ? ip : fwd);
            }
            default -> {
                String[] w = whois(x.getRemoteAddress().getAddress().getHostAddress());
                if (w[0].isEmpty()) throw new Denied("identitate", 403, "adresa " + ip + " nu e un dispozitiv Tailscale cunoscut");
                if (!w[2].isEmpty()) throw new Denied("identitate", 403, "dispozitivele cu etichetă Tailscale nu au acces");
                if (!logins.contains(w[0])) throw new Denied("cont", 403, "contul Tailscale " + w[0] + " nu are acces");
                return new Who(w[0], w[1], ip);
            }
        }
    }

    private static String remote(HttpExchange x) {
        InetSocketAddress a = x.getRemoteAddress();
        return a == null ? "?" : a.getAddress().getHostAddress();
    }

    /** The device cookie's value, or null. */
    private static String cookie(HttpExchange x) {
        List<String> cookies = x.getRequestHeaders().get("Cookie");
        if (cookies == null) return null;
        for (String header : cookies)
            for (String c : header.split(";")) {
                String kv = c.strip();
                if (kv.startsWith(COOKIE + "=")) return kv.substring(COOKIE.length() + 1);
            }
        return null;
    }

    /** Pairing: a one-time code from the QR link becomes this device's own token, in its cookie. */
    private void login(HttpExchange x, Who who) throws IOException {
        String t = query(x).getOrDefault("t", "");
        if (!access.takePairingCode(t)) {
            access.refused("asociere", who.address(), "cod de asociere greșit, folosit sau expirat");
            html(x, 403, notice("Link expirat", "Linkul de asociere merge o singură dată, " + WebAccess.PAIR_MINUTES
                + " minute. Cere unul nou pe PC: comutatorul „Telefon” → codul QR, sau Enter în terminalul serverului."));
            return;
        }
        String name = deviceName(x, who);
        WebAccess.Paired p = access.pair(name, who.login());
        access.audit(p.device(), who.login(), "asociere", name + " · " + who.address());
        log.println("[web] dispozitiv nou asociat: " + name);
        if (push != null)
            push.notifyAll("AIBRAIN · dispozitiv nou", name + " are acum acces la chat. Nu ești tu? Revocă-l din 🔐.",
                "aibrain-device", null, null);
        // The code leaves the address bar at once (a page that refreshes to /, so it is not kept in the
        // history as a redirect target); the cookie carries the device's token from now on.
        setCookie(x, p.token());
        html(x, 200, LOGGED_IN);
    }

    /** "alexandrus-a54 · Android · Chrome": the tailnet name when known, and the browser. */
    private static String deviceName(HttpExchange x, Who who) {
        String ua = String.valueOf(x.getRequestHeaders().getFirst("User-Agent"));
        String os = ua.contains("Android") ? "Android" : ua.contains("iPhone") || ua.contains("iPad") ? "iOS"
            : ua.contains("Windows") ? "Windows" : ua.contains("Mac OS") ? "macOS" : ua.contains("Linux") ? "Linux" : "";
        String browser = ua.contains("Firefox/") ? "Firefox" : ua.contains("EdgA/") || ua.contains("Edg/") ? "Edge"
            : ua.contains("SamsungBrowser/") ? "Samsung Internet" : ua.contains("Chrome/") ? "Chrome"
            : ua.contains("Safari/") ? "Safari" : "";
        List<String> parts = new ArrayList<>();
        if (who.node() != null && !who.node().isBlank()) parts.add(who.node());
        if (!os.isEmpty()) parts.add(os);
        if (!browser.isEmpty()) parts.add(browser);
        String name = parts.isEmpty() ? "dispozitiv necunoscut" : String.join(" · ", parts);
        return name.length() > 80 ? name.substring(0, 80) : name;
    }

    /**
     * The session cookie: the device's own token. SameSite=Lax, not Strict: the page is opened from
     * other apps (the QR scanner, the installed app's icon on Android), which are cross-site
     * navigations, and a Strict cookie would not go with them. Lax still keeps it off cross-site POSTs
     * and fetches; those also need the X-AIBRAIN header (see body), and every GET only reads.
     */
    private void setCookie(HttpExchange x, String value) {
        x.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + value
            + "; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "")
            + "; Max-Age=" + TimeUnit.DAYS.toSeconds(WebAccess.IDLE_DAYS));
    }

    private void page(HttpExchange x) throws IOException {
        String html = text("index.html").replace("/*THREAD_CSS*/", ThreadHtml.CSS);
        // Renewed on every load: the device stays paired while it is used.
        String c = cookie(x);
        if (c != null) setCookie(x, c);
        html(x, 200, html);
    }

    private static void redirect(HttpExchange x, String to) throws IOException {
        x.getResponseHeaders().set("Location", to);
        send(x, 302, "text/plain; charset=utf-8", new byte[0]);
    }

    // ---------------------------------------------------------------- passkey

    /** A device that has no passkey yet, or has not unlocked lately: only the unlock page works. */
    private void locked(HttpExchange x, String route, WebAccess.Device d) throws Exception {
        switch (route) {
            case "GET /unlock" -> {
                String c = cookie(x);
                if (c != null) setCookie(x, c);
                resource(x, "unlock.html", "text/html; charset=utf-8");
            }
            case "GET /unlock.js" -> resource(x, "unlock.js", "text/javascript; charset=utf-8");
            case "GET /api/passkey" -> passkeyOptions(x, d);
            case "POST /api/passkey/register" -> passkeyRegister(x, d);
            case "POST /api/passkey/unlock" -> passkeyUnlock(x, d);
            default -> {
                if (route.contains(" /api/")) {
                    ObjectNode o = error("blocat: deblochează cu amprenta");
                    o.put("locked", true);
                    json(x, 401, o);
                } else if (route.startsWith("GET ")) {
                    redirect(x, "/unlock");
                } else {
                    json(x, 401, error("blocat: deblochează cu amprenta"));
                }
            }
        }
    }

    /** What the unlock page asks the browser for: a new passkey, or a signature with this device's one. */
    private void passkeyOptions(HttpExchange x, WebAccess.Device d) throws IOException {
        String challenge = WebAccess.random(32);
        challenges.put(d.id, new String[]{challenge, String.valueOf(System.currentTimeMillis() + CHALLENGE_MS)});
        ObjectNode o = M.createObjectNode();
        o.put("register", !d.hasPasskey());
        o.put("rpId", rpId);
        o.put("challenge", challenge);
        o.put("userId", Passkey.enc(d.id.getBytes(StandardCharsets.UTF_8)));
        o.put("user", d.login.isEmpty() ? "aibrain" : d.login);
        o.put("device", d.name);
        if (d.hasPasskey()) o.put("credId", d.credId);
        o.put("hours", unlockHours());
        json(x, 200, o);
    }

    /** The challenge given to this device, used up (valid once, for a few minutes). */
    private String challenge(WebAccess.Device d) {
        String[] c = challenges.remove(d.id);
        return c == null || Long.parseLong(c[1]) < System.currentTimeMillis() ? null : c[0];
    }

    private void passkeyRegister(HttpExchange x, WebAccess.Device d) throws Exception {
        JsonNode body = body(x);
        if (d.hasPasskey()) throw new BadRequest(409, "dispozitivul are deja un passkey");
        Passkey.Registered r;
        try {
            r = Passkey.register(body, rpId, origin, challenge(d));
        } catch (Passkey.Refused e) {
            access.audit(d, null, "passkey refuzat", e.getMessage());
            throw new BadRequest(400, "passkey refuzat: " + e.getMessage());
        }
        access.setPasskey(d, r.credId(), r.publicKey(), r.alg(), r.signCount());
        d.unlockedUntil = System.currentTimeMillis() + unlockMs;
        access.audit(d, null, "passkey înregistrat", null);
        log.println("[web] passkey înregistrat · " + d.name);
        json(x, 200, M.createObjectNode().put("ok", true));
    }

    private void passkeyUnlock(HttpExchange x, WebAccess.Device d) throws Exception {
        JsonNode body = body(x);
        if (!d.hasPasskey()) throw new BadRequest(409, "dispozitivul nu are încă un passkey");
        long count;
        try {
            count = Passkey.verify(body, rpId, origin, challenge(d), d.credId, d.publicKey, d.alg, d.signCount);
        } catch (Passkey.Refused e) {
            access.audit(d, null, "deblocare refuzată", e.getMessage());
            throw new BadRequest(403, "deblocare refuzată: " + e.getMessage());
        }
        access.setSignCount(d, count);
        d.unlockedUntil = System.currentTimeMillis() + unlockMs;
        access.audit(d, null, "deblocat", null);
        json(x, 200, M.createObjectNode().put("ok", true));
    }

    private void lock(HttpExchange x, WebAccess.Device d) throws Exception {
        body(x);
        d.unlockedUntil = 0;
        did("blocat", null, null);
        json(x, 200, M.createObjectNode().put("ok", true));
    }

    // ---------------------------------------------------------------- devices

    /** The paired devices and the latest lines of the audit log. */
    private void devices(HttpExchange x, WebAccess.Device me) throws Exception {
        ObjectNode o = M.createObjectNode();
        o.put("current", me.id);
        o.put("passkey", secure);
        o.put("unlockHours", unlockHours());
        o.put("idleDays", WebAccess.IDLE_DAYS);
        ArrayNode list = o.putArray("devices");
        long now = System.currentTimeMillis();
        for (WebAccess.Device d : access.devices()) {
            ObjectNode n = list.addObject();
            n.put("id", d.id);
            n.put("name", d.name);
            n.put("login", d.login);
            n.put("created", d.created);
            n.put("lastSeen", d.lastSeen());
            n.put("passkey", d.hasPasskey());
            n.put("unlocked", d.unlocked(now));
        }
        ArrayNode audit = o.putArray("audit");
        for (JsonNode line : access.auditTail(60)) audit.add(line);
        json(x, 200, o);
    }

    private void revokeDevice(HttpExchange x, WebAccess.Device me) throws Exception {
        String id = body(x).path("id").asText("");
        WebAccess.Device target = null;
        for (WebAccess.Device d : access.devices()) if (d.id.equals(id)) target = d;
        if (target == null || !access.revoke(id)) throw new BadRequest(404, "dispozitivul nu mai e asociat");
        did("revocat", null, target.name + (target.id.equals(me.id) ? " (acesta)" : ""));
        log.println("[web] dispozitiv revocat: " + target.name);
        json(x, 200, M.createObjectNode().put("ok", true));
    }

    /** One write action in the audit log, by the device of the request in progress. */
    private void did(String action, Project p, String detail) {
        audited.set(true);
        String where = p == null ? "" : p.engine.root().getFileName() + (p.engine.topic().isEmpty() ? "" : " · " + p.engine.topic());
        String d = detail == null ? "" : detail.strip();
        if (d.length() > 2000) d = d.substring(0, 2000) + "…";
        Who who = currentWho.get();
        access.audit(currentDevice.get(), who == null ? null : who.login(), action,
            where.isEmpty() ? d : d.isEmpty() ? where : where + ": " + d);
    }

    private void threads(HttpExchange x) throws Exception {
        ArrayNode out = M.createArrayNode();
        for (ThreadInfo t : ChatEngine.threads()) {
            ObjectNode o = out.addObject();
            o.put("id", t.id());
            o.put("root", t.root());
            o.put("topic", t.topic());
            o.put("name", t.label());
            o.put("project", t.project());
            o.put("updatedAt", t.updatedAt());
            o.put("messages", t.messages());
        }
        json(x, 200, out);
    }

    /**
     * The thread from {@code after} on (or the last page when {@code after} is missing), the turn
     * in progress and the usage. With {@code wait=1} it answers when something changes (a new
     * message, an agent done) or after {@value #WAIT_MS} ms: the page asks again at once.
     */
    private void thread(HttpExchange x) throws Exception {
        Map<String, String> q = query(x);
        Project p = project(q.get("root"), q.get("topic"));
        Integer after = q.containsKey("after") ? number(q.get("after")) : null;
        if (after != null && "1".equals(q.get("wait"))) {
            String sig = q.getOrDefault("sig", "");
            long end = System.currentTimeMillis() + WAIT_MS;
            while (p.engine.count() <= after && signature(p).equals(sig) && System.currentTimeMillis() < end)
                Thread.sleep(300);
        }
        // Who works first, the messages after: an agent's answer is stored before it counts as done, so
        // "nobody works" here means every answer is in the entries below (never one in between).
        List<ChatEngine.Queued> queued = p.engine.queued();
        List<ChatEngine.Live> live = p.engine.live();
        String signature = signature(live, queued);
        List<Entry> entries = after == null ? p.engine.last(PAGE) : p.engine.after(after);
        ObjectNode o = M.createObjectNode();
        o.put("root", p.engine.root().toString());
        o.put("count", p.engine.count());
        o.set("entries", entries(entries));
        o.put("sig", signature);
        ArrayNode waiting = o.putArray("queued");
        for (ChatEngine.Queued m : queued) {
            ObjectNode w = waiting.addObject();
            w.put("id", m.id());
            w.put("html", ThreadHtml.queued(m));
        }
        // Every turn of this app (web and desktop tab), with what the agent has done so far.
        ArrayNode running = o.putArray("running");
        for (ChatEngine.Live l : live) {
            ObjectNode r = running.addObject();
            r.put("agent", l.agent());
            r.put("seq", l.seq());
            r.put("elapsedMs", l.elapsedMs());
            r.put("n", l.steps().size());
            r.put("html", ThreadHtml.pending(l.agent(), l.seq(), l.steps()));
        }
        o.set("usage", usage(p.engine));
        o.set("kpis", M.valueToTree(p.engine.routerCard()));
        o.set("router", M.valueToTree(p.engine.routerState()));
        o.set("journal", M.valueToTree(p.engine.journalCard()));
        o.set("memory", M.valueToTree(MemoryIndexer.card()));
        json(x, 200, o);
    }

    private void older(HttpExchange x) throws Exception {
        Map<String, String> q = query(x);
        Project p = project(q.get("root"), q.get("topic"));
        int before = number(q.get("before"));
        ObjectNode o = M.createObjectNode();
        o.set("entries", entries(p.engine.before(before, PAGE)));
        json(x, 200, o);
    }

    private void send(HttpExchange x) throws Exception {
        JsonNode body = body(x);
        Project p = project(body.path("root").asText(null), body.path("topic").asText(""));
        String text = body.path("text").asText("").strip();
        // Written before it runs: a command that hangs or fails is in the log all the same.
        did(text.startsWith("!") ? "comandă" : text.startsWith("/check") ? "verificare"
            : text.equals("/new") ? "sesiuni noi" : "mesaj", p, text);
        if (text.equals("/new")) {
            newSessions(x, p);
            return;
        }
        if (ChatEngine.isCommand(text)) {
            // /check sets the project's check; !cmd runs a command in the thread's folder (its line comes when it ends).
            Entry line;
            try {
                line = p.engine.command(text);
            } catch (IllegalArgumentException e) {
                throw new BadRequest(400, e.getMessage());
            }
            log.println("[web] " + (line == null ? "comandă" : "setare") + " · " + p.engine.root().getFileName());
            ObjectNode o = M.createObjectNode();
            o.put("seq", line == null ? 0 : line.seq());
            json(x, 200, o);
            return;
        }
        Route route = ChatEngine.parse(text);
        if (route == null) throw new BadRequest(400, "Începe mesajul cu @claude, @codex sau @both, urmat de text.");
        // A recipient still working (or with a message waiting): this one waits in the queue, and goes by itself.
        ChatEngine.Claim claim = p.engine.claimOrQueue(route);
        if (claim.queued() > 0) {
            log.println("[web] în coadă → " + String.join(", ", route.recipients()) + " · " + p.engine.root().getFileName());
            ObjectNode o = M.createObjectNode();
            o.put("seq", 0);
            o.put("queued", claim.queued());
            json(x, 200, o);
            return;
        }
        CompletableFuture<Integer> stored = new CompletableFuture<>();
        Thread turn = new Thread(() -> {
            try {
                p.engine.send(claim, route, new ChatEngine.Listener() {
                    @Override public void sent(Entry message) {
                        stored.complete(message.seq());
                        log.println("[web] #" + message.seq() + " → " + String.join(", ", route.recipients())
                            + " · " + p.engine.root().getFileName());
                    }
                    @Override public void reply(Entry reply) {}
                });
            } catch (Exception e) {
                stored.completeExceptionally(e);
                if (!(e instanceof ChatEngine.BusyException)) log.println("[web] tur eșuat: " + e);
            }
        }, "aibrain-web-turn");
        turn.setDaemon(true);
        turn.start();
        int seq;
        try {
            seq = stored.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof ChatEngine.BusyException b) throw new BadRequest(409, b.getMessage());
            throw e;
        }
        ObjectNode o = M.createObjectNode();
        o.put("seq", seq);
        json(x, 200, o);
    }

    private void newSessions(HttpExchange x) throws Exception {
        JsonNode b = body(x);
        newSessions(x, project(b.path("root").asText(null), b.path("topic").asText("")));
    }

    private void newSessions(HttpExchange x, Project p) throws Exception {
        if (!Boolean.TRUE.equals(audited.get())) did("sesiuni noi", p, null);
        Entry marker;
        try {
            marker = p.engine.newSessions();
        } catch (ChatEngine.BusyException e) {
            throw new BadRequest(409, e.getMessage());
        }
        ObjectNode o = M.createObjectNode();
        o.put("seq", marker.seq());
        json(x, 200, o);
    }

    /** A topic thread's branch: {branch, base, dirty, ahead, behind}; {} for the main thread. */
    private void branch(HttpExchange x) throws Exception {
        Map<String, String> q = query(x);
        Project p = project(q.get("root"), q.get("topic"));
        ObjectNode o = M.createObjectNode();
        if (p.engine.branch() != null) {
            ThreadTree.Status s = p.engine.gitStatus();
            o.put("branch", s.branch());
            o.put("base", s.base());
            o.put("dirty", s.dirty());
            o.put("ahead", s.ahead());
            o.put("behind", s.behind());
        }
        json(x, 200, o);
    }

    /** Commit, bring the project's branch in, or merge into it; the thread gets a line about it. */
    private void gitAction(HttpExchange x, String what) throws Exception {
        JsonNode body = body(x);
        Project p = project(body.path("root").asText(null), body.path("topic").asText(""));
        did(what, p, what.equals("commit") ? body.path("message").asText("") : null);
        Entry note;
        try {
            note = switch (what) {
                case "commit" -> p.engine.commit(body.path("message").asText(""));
                case "update" -> p.engine.update();
                default -> p.engine.merge();
            };
        } catch (ChatEngine.BusyException e) {
            throw new BadRequest(409, e.getMessage());
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new BadRequest(409, e.getMessage());
        }
        log.println("[web] " + what + " · " + p.engine.branch() + ": " + note.text());
        ObjectNode o = M.createObjectNode();
        o.put("seq", note.seq());
        o.put("message", note.text());
        json(x, 200, o);
    }

    /** A new thread (topic) of a project that already has one; answers with its id and topic. */
    private void newTopic(HttpExchange x) throws Exception {
        JsonNode body = body(x);
        String topic = ChatStore.topic(body.path("topic").asText(""));
        if (topic.isEmpty()) throw new BadRequest(400, "scrie subiectul firului nou");
        Project p = project(body.path("root").asText(null), topic, true);
        did("fir nou", p, null);
        log.println("[web] fir nou „" + topic + "” · " + p.engine.root().getFileName());
        ObjectNode o = M.createObjectNode();
        o.put("id", p.engine.threadId());
        o.put("root", p.engine.root().toString());
        o.put("topic", p.engine.topic());
        json(x, 200, o);
    }

    // ---------------------------------------------------------------- notifications

    private WebPush push() throws BadRequest {
        if (push == null) throw new BadRequest(503, "notificările nu sunt disponibile pe acest server (vezi jurnalul)");
        return push;
    }

    private void pushInfo(HttpExchange x) throws Exception {
        WebPush push = push();
        ObjectNode o = M.createObjectNode();
        o.put("key", push.publicKey());
        o.put("count", push.count());
        json(x, 200, o);
    }

    private void pushSubscribe(HttpExchange x) throws Exception {
        WebPush push = push();
        try {
            push.subscribe(body(x));
        } catch (IllegalArgumentException e) {
            throw new BadRequest(400, e.getMessage());
        }
        log.println("[web] notificări pornite pe un dispozitiv (" + push.count() + " în total)");
        pushInfo(x);
    }

    private void pushUnsubscribe(HttpExchange x) throws Exception {
        WebPush push = push();
        push.unsubscribe(body(x).path("endpoint").asText(""));
        pushInfo(x);
    }

    private void pushTest(HttpExchange x) throws Exception {
        WebPush push = push();
        push.notifyAll("AIBRAIN", "Notificările merg: vei afla aici când termină un agent.", "aibrain-test", null, null);
        pushInfo(x);
    }

    /** The diff of what the turn answered by #seq changed in the project, as HTML. */
    private void diff(HttpExchange x) throws Exception {
        Map<String, String> q = query(x);
        Project p = project(q.get("root"), q.get("topic"));
        int seq = number(q.get("seq"));
        ChatEngine.Changes ch = changes(p, seq);
        String unified;
        try {
            unified = p.engine.diff(seq);
        } catch (IllegalStateException e) {
            throw new BadRequest(404, e.getMessage());
        }
        ObjectNode o = M.createObjectNode();
        o.put("html", ThreadHtml.diff(seq, unified, ch));
        json(x, 200, o);
    }

    private static ChatEngine.Changes changes(Project p, int seq) throws Exception {
        Entry e = p.engine.entry(seq);
        if (e == null) throw new BadRequest(404, "nu există mesajul #" + seq);
        if (e.changes() == null) throw new BadRequest(404, "răspunsul #" + seq + " nu are modificări înregistrate");
        return e.changes();
    }

    /** Undo a turn's changes in the project (refused when the files changed since). */
    private void revert(HttpExchange x) throws Exception {
        JsonNode body = body(x);
        Project p = project(body.path("root").asText(null), body.path("topic").asText(""));
        int seq = body.path("seq").asInt(0);
        changes(p, seq);
        did("anulare", p, "#" + seq);
        Entry marker;
        try {
            marker = p.engine.revert(seq);
        } catch (ChatEngine.BusyException e) {
            throw new BadRequest(409, e.getMessage());
        } catch (IllegalStateException e) {
            throw new BadRequest(409, e.getMessage());
        }
        log.println("[web] modificările turului #" + seq + " anulate · " + p.engine.root().getFileName());
        ObjectNode o = M.createObjectNode();
        o.put("seq", marker.seq());
        json(x, 200, o);
    }

    /** Back to the project as it was before a message: {seq: the line, reverted: [answers]}. */
    private void rewind(HttpExchange x) throws Exception {
        JsonNode body = body(x);
        Project p = project(body.path("root").asText(null), body.path("topic").asText(""));
        did("revenire", p, "înainte de #" + body.path("seq").asInt());
        ChatEngine.Rewind r;
        try {
            r = p.engine.rewind(body.path("seq").asInt());
        } catch (ChatEngine.BusyException | IllegalStateException e) {
            throw new BadRequest(409, e.getMessage());
        }
        log.println("[web] revenire înainte de #" + body.path("seq").asInt() + " · " + r.reverted());
        ObjectNode o = M.createObjectNode();
        o.put("seq", r.marker().seq());
        ArrayNode a = o.putArray("reverted");
        for (int s : r.reverted()) a.add(s);
        json(x, 200, o);
    }

    private void unqueue(HttpExchange x) throws Exception {
        JsonNode body = body(x);
        Project p = project(body.path("root").asText(null), body.path("topic").asText(""));
        did("scos din coadă", p, "#" + body.path("id").asInt());
        boolean removed;
        try {
            removed = p.engine.cancelQueued(body.path("id").asInt());
        } catch (ChatEngine.BusyException e) {
            throw new BadRequest(409, e.getMessage());
        }
        if (!removed) throw new BadRequest(404, "Mesajul nu mai e în coadă.");
        ObjectNode o = M.createObjectNode();
        o.put("ok", true);
        json(x, 200, o);
    }

    /** Stop the agents of one thread (root, topic; optional agent); without root, every thread (older pages). */
    private void stop(HttpExchange x) throws Exception {
        JsonNode body = body(x);
        String root = body.path("root").asText(null);
        String agent = body.path("agent").asText(null);
        if (agent != null && !ChatEngine.AGENTS.contains(agent)) throw new BadRequest(400, "agent necunoscut: " + agent);
        if (root == null || root.isBlank()) {
            did("stop", null, "toți agenții");
            ChatEngine.cancel();
        } else {
            Project p = project(root, body.path("topic").asText(""));
            did("stop", p, agent == null ? "agenții firului" : agent);
            p.engine.stop(agent);
        }
        ObjectNode o = M.createObjectNode();
        o.put("ok", true);
        json(x, 200, o);
    }

    // ---------------------------------------------------------------- helpers

    /** Only a thread that already exists: the agents never start in a directory chosen by a request. */
    private Project project(String root, String topic) throws Exception {
        return project(root, topic, false);
    }

    /**
     * {@code create}: a new topic of a project that already has a thread (the project itself must
     * exist, so the agents still never start in a directory chosen by a request).
     */
    private Project project(String root, String topic, boolean create) throws Exception {
        if (root == null || root.isBlank()) throw new BadRequest(400, "lipsește proiectul (root)");
        String t = ChatStore.topic(topic);
        String key = root + "\n" + t;
        Project open = projects.get(key);
        if (open != null) return open;
        boolean project = false, thread = false;
        for (ThreadInfo i : ChatEngine.threads())
            if (i.root().equals(root)) {
                project = true;
                thread |= i.topic().equals(t);
            }
        if (!project) throw new BadRequest(404, "nu există un fir de chat pentru " + root);
        if (!thread && !create) throw new BadRequest(404, "nu există firul „" + t + "” în " + root);
        synchronized (projects) {
            open = projects.get(key);
            if (open == null) {
                open = new Project(ChatEngine.open(Path.of(root), t));
                projects.put(key, open);
            }
            return open;
        }
    }

    private static String signature(Project p) throws Exception {
        return signature(p.engine.live(), p.engine.queued());
    }

    private static String signature(List<ChatEngine.Live> live, List<ChatEngine.Queued> queued) {
        List<String> parts = new ArrayList<>();
        for (ChatEngine.Live l : live) parts.add(l.agent() + ":" + l.seq() + ":" + l.steps().size());
        Collections.sort(parts);
        for (ChatEngine.Queued q : queued) parts.add("q" + q.id() + (q.starting() ? "s" : ""));
        parts.add("m" + MemoryIndexer.changes());   // the memory card's progress, when this process indexes
        return String.join(",", parts);
    }

    private static ArrayNode entries(List<Entry> list) {
        ArrayNode a = M.createArrayNode();
        for (Entry e : list) {
            ObjectNode o = a.addObject();
            o.put("seq", e.seq());
            o.put("author", e.author());
            if (e.replyTo() != null) o.put("replyTo", e.replyTo());
            o.put("html", ThreadHtml.entry(e));
        }
        return a;
    }

    /** One card per agent, worded like the desktop Consum panel. */
    static ArrayNode usage(ChatEngine engine) throws Exception {
        ArrayNode cards = M.createArrayNode();
        List<AgentUsage> usage = engine.usage();
        List<AgentStatus> status = engine.status();
        for (int i = 0; i < ChatEngine.AGENTS.size(); i++) {
            String agent = ChatEngine.AGENTS.get(i);
            AgentUsage u = usage.get(i);
            AgentStatus st = status.get(i);
            ObjectNode c = cards.addObject();
            c.put("agent", agent);
            c.put("name", ThreadHtml.name(agent));
            c.put("model", u != null && u.last() != null && u.last().model() != null ? u.last().model() : "");
            c.put("session", st.sessionId() != null ? "sesiune activă"
                : st.deliveredSeq() > 0 ? "sesiune nouă la următorul mesaj" : "fără sesiune");
            if (u == null) continue;
            boolean stale = st.sessionId() == null || !st.sessionId().equals(u.sessionId());
            c.put("stale", stale);
            c.put("context", stale ? "—" : UsageText.context(u));
            c.put("contextShare", stale ? 0 : UsageText.contextShare(u));
            c.put("totals", UsageText.session(u));
            var limits = u.last() == null ? null : u.last().limits();
            if (limits != null) {
                ArrayNode l = c.putArray("limits");
                for (Window w : new Window[]{limits.primary(), limits.secondary()}) {
                    if (w == null) continue;
                    ObjectNode o = l.addObject();
                    o.put("name", UsageText.windowName(w));
                    o.put("percent", w.usedPercent() == null ? null : Math.round(w.usedPercent()));     // null: not known
                    String r = UsageText.resets(w);
                    o.put("resets", r.isEmpty() ? "" : "resetare " + r);
                }
                if (limits.plan() != null) c.put("plan", limits.plan());
            }
        }
        return cards;
    }

    private static int number(String s) throws BadRequest {
        try {
            return Integer.parseInt(s == null ? "" : s.strip());
        } catch (NumberFormatException e) {
            throw new BadRequest(400, "număr invalid: " + s);
        }
    }

    private static Map<String, String> query(HttpExchange x) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = x.getRequestURI().getRawQuery();
        if (raw == null) return out;
        for (String kv : raw.split("&")) {
            int eq = kv.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? kv : kv.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8);
            out.putIfAbsent(k, v);
        }
        return out;
    }

    /**
     * A JSON request body. The custom header makes a cross-site form or fetch impossible without a
     * CORS preflight, which this server never allows; the SameSite=Lax cookie is not sent with a
     * cross-site POST either.
     */
    private static JsonNode body(HttpExchange x) throws Exception {
        if (!"1".equals(x.getRequestHeaders().getFirst("X-AIBRAIN")))
            throw new BadRequest(403, "cerere refuzată (lipsește antetul X-AIBRAIN)");
        try (InputStream in = x.getRequestBody()) {
            byte[] b = in.readNBytes(MAX_BODY + 1);
            if (b.length > MAX_BODY) throw new BadRequest(413, "mesaj prea mare");
            return b.length == 0 ? M.createObjectNode() : M.readTree(b);
        }
    }

    private static ObjectNode error(String message) {
        ObjectNode o = M.createObjectNode();
        o.put("error", message);
        return o;
    }

    private static void security(HttpExchange x) {
        var h = x.getResponseHeaders();
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        h.set("X-Frame-Options", "DENY");
        // Scripts only from this server (none inline): agent text can never run as code; no outside images.
        h.set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
    }

    private static void json(HttpExchange x, int status, JsonNode body) throws IOException {
        send(x, status, "application/json; charset=utf-8", M.writeValueAsBytes(body));
    }

    private static void html(HttpExchange x, int status, String body) throws IOException {
        send(x, status, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void resource(HttpExchange x, String name, String type) throws IOException {
        send(x, 200, type, text(name).getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange x, int status, String type, byte[] body) throws IOException {
        security(x);
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(status, body.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(body);
        }
    }

    private static final Map<String, String> RESOURCES = new ConcurrentHashMap<>();

    private static final Map<String, byte[]> BINARY = new ConcurrentHashMap<>();

    private static byte[] bytes(String name) throws IOException {
        byte[] cached = BINARY.get(name);
        if (cached != null) return cached;
        try (InputStream in = ChatServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new IOException("lipsește resursa web/" + name);
            byte[] b = in.readAllBytes();
            BINARY.put(name, b);
            return b;
        }
    }

    private static String text(String name) throws IOException {
        String cached = RESOURCES.get(name);
        if (cached != null) return cached;
        try (InputStream in = ChatServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new IOException("lipsește resursa web/" + name);
            String s = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            RESOURCES.put(name, s);
            return s;
        }
    }

    private static final String LOGGED_IN = """
        <!doctype html><html lang="ro"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <meta http-equiv="refresh" content="0;url=/">
        <title>AIBRAIN</title><style>body{margin:0;background:#0F1115;color:#E8EAF0;
        font:17px/1.6 "Noto Sans",sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
        a{color:#E3B04B}</style></head><body><p><a href="/">Deschide chatul</a></p></body></html>""";

    private static final String NO_TOKEN = notice("AIBRAIN chat", "Acest dispozitiv nu e asociat (sau a fost revocat, "
        + "ori nu a mai fost folosit " + WebAccess.IDLE_DAYS + " de zile). Pe PC, în tab-ul Chat: comutatorul „Telefon” → "
        + "codul QR, și scanează-l. Linkul merge o singură dată, " + WebAccess.PAIR_MINUTES + " minute.");

    /** A small page with a title and a line of text (escaped). */
    static String notice(String title, String text) {
        return """
            <!doctype html><html lang="ro"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>AIBRAIN</title><style>body{margin:0;background:#0F1115;color:#E8EAF0;
            font:17px/1.6 "Noto Sans",sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
            div{max-width:420px;padding:24px}</style></head><body><div>
            <h2>%s</h2><p>%s</p></div></body></html>""".formatted(esc(title), esc(text));
    }

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
