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
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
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
 * <p>Access: every request needs the token from {@code ~/.aibrain/web-token} (created on first
 * start), given once through the printed link ({@code /login?t=…}, which sets an HttpOnly,
 * SameSite=Lax cookie) or as {@code Authorization: Bearer …}. Through the chat the agents can
 * read and change files and run commands, so the server listens by default only on the Tailscale
 * interface (private network between the user's devices), or on localhost when there is none.
 * Only threads that already exist can be opened, so a request cannot point the agents at another
 * directory.
 */
public final class ChatServer {

    public static final int DEFAULT_PORT = 8765;
    private static final ObjectMapper M = new ObjectMapper();
    private static final String COOKIE = "aibrain_t";
    private static final int MAX_BODY = 256 * 1024;
    private static final long WAIT_MS = 25_000;
    private static final int PAGE = 60;

    /** A project thread opened by the server. */
    private static final class Project {
        final ChatEngine engine;

        Project(ChatEngine engine) { this.engine = engine; }
    }

    private final byte[] token;
    private final Map<String, Project> projects = new ConcurrentHashMap<>();
    private final PrintStream log;
    /** Reached through HTTPS (tailscale serve): the cookie is marked Secure. */
    private final boolean secure;

    /** Phone notifications (set by start). */
    WebPush push;
    AutoCloseable unwatch = () -> { };

    ChatServer(String token, PrintStream log, boolean secure) {
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.log = log;
        this.secure = secure;
    }

    // ---------------------------------------------------------------- start

    /** A running server: the link for the phone, how it is reached, and stop. */
    public static final class Handle {
        private final HttpServer http;
        private final java.util.concurrent.ExecutorService pool;
        private final ChatServer server;
        /** The login link with the token: what the QR code holds. */
        public final String url;
        /** Whether it is reached over HTTPS (tailscale serve): the phone can install it as an app. */
        public final boolean https;
        /** Romanian lines about how the phone reaches it. */
        public final List<String> notes = new ArrayList<>();
        public final Path tokenFile;
        public final String address;

        private Handle(HttpServer http, java.util.concurrent.ExecutorService pool, ChatServer server, String url,
                       boolean https, Path tokenFile, String address) {
            this.http = http;
            this.pool = pool;
            this.server = server;
            this.url = url;
            this.https = https;
            this.tokenFile = tokenFile;
            this.address = address;
        }

        /** Stop listening. A turn already running finishes and is stored. */
        public void stop() {
            http.stop(0);
            pool.shutdownNow();
            try {
                server.unwatch.close();
            } catch (Exception ignore) {
                // nothing to undo
            }
        }
    }

    /**
     * Start listening.
     * {@code bind}: an address, "lan", "tailscale", or null for Tailscale else localhost.
     * {@code https}: behind {@code tailscale serve} (HTTPS with a real certificate on the MagicDNS
     * name, which the phone can install as an app): listen on localhost only, link to that name.
     * {@code publicUrl}: the address the phone uses, when it is not this server's own.
     */
    public static Handle start(String bind, int port, boolean newToken, boolean https, String publicUrl,
                               PrintStream log) throws Exception {
        ChatEngine.migrate();
        Path tokenFile = tokenFile();
        String token = token(tokenFile, newToken);
        String base = publicUrl == null ? null : publicUrl.replaceAll("/+$", "");
        if (https) {
            if (bind == null) bind = "127.0.0.1";
            if (base == null) {
                String name = tailscaleName();
                if (name == null)
                    throw new IllegalArgumentException("nu am aflat numele MagicDNS al acestui PC (tailscale status); "
                        + "Tailscale e pornit, cu MagicDNS activat?");
                base = "https://" + name;
            }
        }
        InetAddress addr = address(bind);
        ChatServer server = new ChatServer(token, log, base != null && base.startsWith("https://"));
        try {
            server.push = new WebPush(tokenFile.toAbsolutePath().getParent(), log);
        } catch (Exception e) {
            // A broken key file must not keep the chat from starting: only notifications are off.
            log.println("[web] notificările nu sunt disponibile: " + e);
        }
        WebPush push = server.push;
        if (push != null) server.unwatch = ChatEngine.onFinished((engine, reply) -> {
            String who = reply.author().equals("codex") ? "Codex" : "Claude";
            String project = engine.root().getFileName().toString()
                + (engine.topic().isEmpty() ? "" : " · " + engine.topic());
            String text = reply.text() == null ? "" : reply.text().strip().replaceAll("\\s+", " ");
            if (text.length() > 160) text = text.substring(0, 159) + "…";
            push.notifyAll(who + (reply.ok() ? " a terminat" : " a eșuat") + " · " + project,
                "#" + reply.seq() + (text.isEmpty() ? "" : " · " + text), "aibrain-" + engine.threadId() + "-" + reply.author(),
                engine.root().toString(), engine.topic());
        });
        HttpServer http;
        try {
            http = HttpServer.create(new InetSocketAddress(addr, port), 0);
        } catch (java.net.BindException e) {
            throw new IllegalStateException("portul " + port + " e ocupat pe " + addr.getHostAddress()
                + ": serverul web rulează probabil deja (din terminal sau serviciul aibrain-web)");
        }
        http.createContext("/", server::handle);
        var pool = Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "aibrain-web");
            t.setDaemon(true);
            return t;
        });
        http.setExecutor(pool);
        http.start();

        String host = addr.getHostAddress();
        int bound = http.getAddress().getPort();
        String url = (base != null ? base : "http://" + host + ":" + bound) + "/login?t=" + token;
        Handle h = new Handle(http, pool, server, url, base != null && base.startsWith("https://"), tokenFile,
            host + ":" + bound);
        if (https) {
            h.notes.add("HTTPS prin tailscale serve: " + base + " (doar în rețeaua ta Tailscale).");
            if (!servesPort(bound))
                h.notes.add("Atenție: tailscale serve nu trimite încă la portul " + bound
                    + ". Rulează o dată: sudo tailscale serve --bg " + bound);
            h.notes.add("Pe telefon, din Chrome: meniu → Instalează aplicația.");
        } else if (addr.isLoopbackAddress()) {
            h.notes.add("Doar pe acest calculator (localhost): nu am găsit interfața Tailscale (tailscale0).");
            h.notes.add("Pentru telefon: instalează Tailscale pe PC și pe telefon, apoi repornește serverul.");
        } else if (isTailscale(addr)) {
            h.notes.add("Prin Tailscale: telefonul trebuie să fie în aceeași rețea Tailscale (aplicația pornită).");
        } else {
            h.notes.add("Atenție: adresă în afara Tailscale. Oricine din rețeaua aceasta ajunge la pagină;");
            h.notes.add("fără token nu vede nimic, dar folosește asta doar într-o rețea în care ai încredere.");
        }
        return h;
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
            h.notes.add("Pentru aplicație instalabilă pe telefon (HTTPS): rulează o dată sudo tailscale serve --bg "
                + port + ", apoi pornește din nou accesul.");
        return h;
    }

    /** The terminal server ({@code dual-cli --serve}): start, print the link and QR code, run until Ctrl+C. */
    public static void serve(String bind, int port, boolean newToken, boolean https, String publicUrl,
                             PrintStream out) throws Exception {
        Handle h = start(bind, port, newToken, https, publicUrl, out);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            ChatEngine.cancel();   // no agent keeps running without the server
            h.stop();
        }));
        out.println("AIBRAIN web chat · ascult pe " + h.address);
        h.notes.forEach(out::println);
        out.println();
        out.println("Deschide pe telefon (o singură dată; apoi rămâi autentificat):");
        out.println(h.url);
        out.println();
        try {
            out.print(qr(h.url));
        } catch (Exception e) {
            out.println("(codul QR nu a putut fi generat: " + e.getMessage() + ")");
        }
        out.println("Tokenul e în " + h.tokenFile + " · un token nou: --new-token · oprire: Ctrl+C");
        Thread.currentThread().join();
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

    static Path tokenFile() {
        String override = System.getenv("AIBRAIN_WEB_TOKEN_FILE");
        if (override != null && !override.isBlank()) return Path.of(override);
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".aibrain", "web-token");
    }

    /** The stored token, created (owner-only file) when missing or when a new one is asked for. */
    static String token(Path file, boolean renew) throws IOException {
        if (!renew && Files.exists(file)) {
            String t = Files.readString(file, StandardCharsets.UTF_8).strip();
            if (t.length() >= 32) return t;
        }
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        String t = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, t + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // not a POSIX file system
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        return t;
    }

    static InetAddress address(String bind) throws Exception {
        if (bind == null || bind.equals("tailscale")) {
            InetAddress ts = interfaceAddress("tailscale0");
            if (ts != null) return ts;
            if (bind != null) throw new IllegalArgumentException("nu există interfața tailscale0 (Tailscale pornit?)");
            return InetAddress.getLoopbackAddress();
        }
        if (bind.equals("lan")) {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual() || ni.getName().startsWith("docker")
                        || ni.getName().startsWith("br-") || ni.getName().startsWith("veth")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a;
            }
            throw new IllegalArgumentException("nu am găsit o adresă în rețeaua locală");
        }
        return InetAddress.getByName(bind);
    }

    private static InetAddress interfaceAddress(String name) throws Exception {
        NetworkInterface ni = NetworkInterface.getByName(name);
        if (ni == null || !ni.isUp()) return null;
        for (InetAddress a : Collections.list(ni.getInetAddresses()))
            if (a instanceof Inet4Address) return a;
        return null;
    }

    /** Tailscale hands out addresses in 100.64.0.0/10. */
    static boolean isTailscale(InetAddress a) {
        byte[] b = a.getAddress();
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
            if (path.equals("/login") && method.equals("GET")) { login(x); return; }
            if (path.equals("/manifest.webmanifest")) { resource(x, "manifest.webmanifest", "application/manifest+json"); return; }
            if (path.equals("/icon.svg")) { resource(x, "icon.svg", "image/svg+xml"); return; }
            // The service worker that shows notifications (static, nothing private in it).
            if (path.equals("/sw.js")) { resource(x, "sw.js", "text/javascript; charset=utf-8"); return; }
            if (path.equals("/icon-192.png") || path.equals("/icon-512.png")) {
                send(x, 200, "image/png", bytes(path.substring(1)));
                return;
            }
            if (!authorized(x)) {
                if (path.startsWith("/api/")) json(x, 401, error("neautentificat: deschide linkul cu token afișat de server"));
                else html(x, 401, NO_TOKEN);
                return;
            }
            switch (method + " " + path) {
                case "GET /" -> page(x);
                case "GET /app.js" -> resource(x, "app.js", "text/javascript; charset=utf-8");
                case "GET /thread.js" -> resource(x, "thread.js", "text/javascript; charset=utf-8");
                case "GET /api/threads" -> threads(x);
                case "GET /api/thread" -> thread(x);
                case "GET /api/older" -> older(x);
                case "POST /api/send" -> send(x);
                case "POST /api/new" -> newSessions(x);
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
                default -> json(x, 404, error("nu există: " + method + " " + path));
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

    private boolean authorized(HttpExchange x) {
        String auth = x.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ") && matches(auth.substring(7).strip())) return true;
        List<String> cookies = x.getRequestHeaders().get("Cookie");
        if (cookies == null) return false;
        for (String header : cookies)
            for (String c : header.split(";")) {
                String kv = c.strip();
                if (kv.startsWith(COOKIE + "=") && matches(kv.substring(COOKIE.length() + 1))) return true;
            }
        return false;
    }

    private boolean matches(String given) {
        return MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8));
    }

    private void login(HttpExchange x) throws IOException {
        String t = query(x).getOrDefault("t", "");
        if (!matches(t)) {
            html(x, 403, NO_TOKEN);
            return;
        }
        // The token leaves the address bar at once (a page that refreshes to /, so it is not kept in
        // the history as a redirect target); the cookie carries it from now on.
        setCookie(x);
        html(x, 200, LOGGED_IN);
    }

    /**
     * The session cookie. SameSite=Lax, not Strict: the page is opened from other apps (the QR
     * scanner, the installed app's icon on Android), which are cross-site navigations, and a Strict
     * cookie would not go with them. Lax still keeps it off cross-site POSTs and fetches; those also
     * need the X-AIBRAIN header (see body), and every GET only reads.
     */
    private void setCookie(HttpExchange x) {
        x.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + new String(token, StandardCharsets.UTF_8)
            + "; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "")
            + "; Max-Age=" + TimeUnit.DAYS.toSeconds(365));
    }

    private void page(HttpExchange x) throws IOException {
        String html = text("index.html").replace("/*THREAD_CSS*/", ThreadHtml.CSS);
        // Renewed on every load: a year from the last use, and a cookie set by an older version
        // (SameSite=Strict) becomes Lax the next time the page is opened in the browser.
        setCookie(x);
        html(x, 200, html);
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

    private void stop(HttpExchange x) throws Exception {
        body(x);
        ChatEngine.cancel();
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
    private static ArrayNode usage(ChatEngine engine) throws Exception {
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
                    o.put("percent", Math.round(w.usedPercent()));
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

    private static final String NO_TOKEN = """
        <!doctype html><html lang="ro"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>AIBRAIN</title><style>body{margin:0;background:#0F1115;color:#E8EAF0;
        font:17px/1.6 "Noto Sans",sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
        div{max-width:420px;padding:24px}</style></head><body><div>
        <h2>AIBRAIN chat</h2><p>Deschide linkul complet afișat de server la pornire (cel cu
        <code>/login?t=…</code>) sau scanează codul QR. După aceea rămâi autentificat pe acest dispozitiv.</p>
        </div></body></html>""";
}
