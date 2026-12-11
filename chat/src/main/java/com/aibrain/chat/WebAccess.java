package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Who may use the web chat: the devices paired with it, each with its own revocable token, and the
 * one-time pairing codes that the QR code carries.
 *
 * <ul>
 *   <li>A pairing code is valid once, for {@value #PAIR_MINUTES} minutes, and only in memory: a
 *       photographed QR code or a link left in a browser history is worth nothing later.</li>
 *   <li>A device token is stored only as a SHA-256 hash ({@code web-devices.json}, owner-only). A
 *       device unused for {@value #IDLE_DAYS} days is forgotten; any device can be revoked.</li>
 *   <li>Every write action (a message, a command, a git action, a pairing, a revocation) and every
 *       refused request goes to {@code web-audit.log}: who, from which device, what.</li>
 * </ul>
 *
 * One instance per state directory, shared by the server and the desktop dialog in one process.
 */
public final class WebAccess {

    public static final int PAIR_MINUTES = 10;
    public static final int IDLE_DAYS = 30;
    private static final long PAIR_MS = TimeUnit.MINUTES.toMillis(PAIR_MINUTES);
    private static final long IDLE_MS = TimeUnit.DAYS.toMillis(IDLE_DAYS);
    /** lastSeen is written to disk at most this often (it is kept exact in memory). */
    private static final long TOUCH_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long AUDIT_MAX = 2L * 1024 * 1024;
    private static final ObjectMapper M = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<Path, WebAccess> OPEN = new ConcurrentHashMap<>();

    /** A paired device. The passkey fields are empty until one is registered. */
    public static final class Device {
        public final String id;
        String hash;
        public final String name;
        public final String login;
        public final long created;
        volatile long lastSeen;
        long savedSeen;
        String credId, publicKey;
        int alg;
        long signCount;
        volatile long unlockedUntil;

        Device(String id, String hash, String name, String login, long created) {
            this.id = id;
            this.hash = hash;
            this.name = name;
            this.login = login;
            this.created = created;
            this.lastSeen = created;
            this.savedSeen = created;
        }

        public long lastSeen() { return lastSeen; }
        public boolean hasPasskey() { return credId != null; }
        public boolean unlocked(long now) { return unlockedUntil > now; }
    }

    private final Path dir;
    private final Path devicesFile;
    private final Path auditFile;
    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final Map<String, Long> pairing = new HashMap<>();
    /** Refusals already written, by kind + address, so a scanner cannot fill the disk. */
    private final Map<String, Long> refusals = new ConcurrentHashMap<>();

    private WebAccess(Path dir) throws IOException {
        this.dir = dir;
        this.devicesFile = dir.resolve("web-devices.json");
        this.auditFile = dir.resolve("web-audit.log");
        load();
    }

    /** The access state kept in {@code dir} (~/.aibrain), shared within this process. */
    public static WebAccess in(Path dir) throws IOException {
        Path key = dir.toAbsolutePath().normalize();
        WebAccess open = OPEN.get(key);
        if (open != null) return open;
        synchronized (OPEN) {
            open = OPEN.get(key);
            if (open == null) {
                open = new WebAccess(key);
                OPEN.put(key, open);
            }
            return open;
        }
    }

    /** The default state directory: ~/.aibrain, or where AIBRAIN_WEB_TOKEN_FILE points (tests). */
    public static WebAccess open() throws IOException {
        return in(ChatServer.stateDir());
    }

    // ---------------------------------------------------------------- pairing

    /** A new one-time pairing code, valid for {@value #PAIR_MINUTES} minutes. */
    public synchronized String newPairingCode() {
        long now = System.currentTimeMillis();
        pairing.values().removeIf(until -> until < now);
        String code = random(32);
        pairing.put(code, now + PAIR_MS);
        return code;
    }

    /** Uses up a pairing code: true once, when it is known and not expired. */
    synchronized boolean takePairingCode(String code) {
        if (code == null || code.isEmpty()) return false;
        Long until = null;
        // Constant-time over the codes in play: no timing hint about a near miss.
        for (Iterator<Map.Entry<String, Long>> it = pairing.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (MessageDigest.isEqual(e.getKey().getBytes(StandardCharsets.UTF_8), code.getBytes(StandardCharsets.UTF_8))) {
                until = e.getValue();
                it.remove();
            }
        }
        return until != null && until >= System.currentTimeMillis();
    }

    /** A paired device and the token its cookie carries ({@code id.secret}; only the hash is kept). */
    record Paired(Device device, String token) {}

    synchronized Paired pair(String name, String login) throws IOException {
        String id = random(9);
        String secret = random(32);
        Device d = new Device(id, sha256(secret), name, login == null ? "" : login, System.currentTimeMillis());
        devices.put(id, d);
        save();
        return new Paired(d, id + "." + secret);
    }

    // ---------------------------------------------------------------- devices

    /** The device a cookie value belongs to, or null (unknown, revoked, malformed, or unused too long). */
    Device device(String token) throws IOException {
        if (token == null) return null;
        int dot = token.indexOf('.');
        if (dot <= 0) return null;
        Device d;
        synchronized (this) {
            d = devices.get(token.substring(0, dot));
        }
        if (d == null) return null;
        if (!MessageDigest.isEqual(d.hash.getBytes(StandardCharsets.UTF_8),
                sha256(token.substring(dot + 1)).getBytes(StandardCharsets.UTF_8))) return null;
        long now = System.currentTimeMillis();
        if (now - d.lastSeen > IDLE_MS) {
            synchronized (this) {
                devices.remove(d.id);
                save();
            }
            audit(d, null, "expirat", "nefolosit " + IDLE_DAYS + " de zile: dispozitivul a fost uitat");
            return null;
        }
        d.lastSeen = now;
        if (now - d.savedSeen > TOUCH_MS) {
            synchronized (this) {
                d.savedSeen = now;
                save();
            }
        }
        return d;
    }

    /** The paired devices, most recently used first; the ones unused too long are dropped first. */
    public synchronized List<Device> devices() throws IOException {
        long now = System.currentTimeMillis();
        if (devices.values().removeIf(d -> now - d.lastSeen > IDLE_MS)) save();
        List<Device> out = new ArrayList<>(devices.values());
        out.sort((a, b) -> Long.compare(b.lastSeen, a.lastSeen));
        return out;
    }

    /** Forget a device: its cookie stops working at once. */
    public synchronized boolean revoke(String id) throws IOException {
        Device d = devices.remove(id);
        if (d == null) return false;
        save();
        return true;
    }

    /** Forget every device (dual-cli --serve --new-token). */
    public synchronized int revokeAll() throws IOException {
        int n = devices.size();
        devices.clear();
        pairing.clear();
        save();
        return n;
    }

    synchronized void setPasskey(Device d, String credId, String publicKey, int alg, long signCount) throws IOException {
        d.credId = credId;
        d.publicKey = publicKey;
        d.alg = alg;
        d.signCount = signCount;
        save();
    }

    synchronized void setSignCount(Device d, long count) throws IOException {
        d.signCount = count;
        save();
    }

    // ---------------------------------------------------------------- audit

    /** One line in the audit log (JSON): when, which device and Tailscale account, what. */
    public void audit(Device d, String login, String action, String detail) {
        ObjectNode o = M.createObjectNode();
        o.put("t", java.time.OffsetDateTime.now().withNano(0).toString());
        if (d != null) {
            o.put("device", d.id);
            o.put("name", d.name);
        }
        String who = login != null ? login : d != null ? d.login : null;
        if (who != null && !who.isEmpty()) o.put("login", who);
        o.put("action", action);
        if (detail != null && !detail.isEmpty()) o.put("detail", detail);
        append(o);
    }

    /** A refused request, written at most once a minute for the same kind and address. */
    public void refused(String kind, String address, String detail) {
        long now = System.currentTimeMillis();
        String key = kind + "|" + address;
        Long last = refusals.get(key);
        if (last != null && now - last < 60_000) return;
        refusals.put(key, now);
        if (refusals.size() > 10_000) refusals.clear();
        ObjectNode o = M.createObjectNode();
        o.put("t", java.time.OffsetDateTime.now().withNano(0).toString());
        o.put("action", "refuzat");
        o.put("kind", kind);
        if (address != null) o.put("from", address);
        if (detail != null && !detail.isEmpty()) o.put("detail", detail);
        append(o);
    }

    private synchronized void append(ObjectNode o) {
        try {
            Files.createDirectories(dir);
            if (Files.exists(auditFile) && Files.size(auditFile) > AUDIT_MAX)
                Files.move(auditFile, auditFile.resolveSibling(auditFile.getFileName() + ".1"),
                    StandardCopyOption.REPLACE_EXISTING);
            boolean fresh = !Files.exists(auditFile);
            Files.writeString(auditFile, M.writeValueAsString(o) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (fresh) ownerOnly(auditFile);
        } catch (IOException e) {
            System.err.println("[web] jurnalul de acces nu a putut fi scris: " + e);
        }
    }

    /** The last {@code n} audit lines, newest first. */
    public synchronized List<JsonNode> auditTail(int n) {
        List<JsonNode> out = new ArrayList<>();
        try {
            if (!Files.exists(auditFile)) return out;
            List<String> lines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0 && out.size() < n; i--) {
                try {
                    out.add(M.readTree(lines.get(i)));
                } catch (Exception ignore) {
                    // a torn line: skip it
                }
            }
        } catch (IOException e) {
            // an unreadable log is an empty one here
        }
        return out;
    }

    public Path auditFile() { return auditFile; }

    // ---------------------------------------------------------------- storage

    private void load() throws IOException {
        if (!Files.exists(devicesFile)) return;
        JsonNode root = M.readTree(devicesFile.toFile());
        for (JsonNode n : root.path("devices")) {
            Device d = new Device(n.path("id").asText(), n.path("hash").asText(), n.path("name").asText(""),
                n.path("login").asText(""), n.path("created").asLong());
            d.lastSeen = n.path("lastSeen").asLong(d.created);
            d.savedSeen = d.lastSeen;
            if (n.hasNonNull("credId")) {
                d.credId = n.path("credId").asText();
                d.publicKey = n.path("publicKey").asText();
                d.alg = n.path("alg").asInt();
                d.signCount = n.path("signCount").asLong();
            }
            if (!d.id.isEmpty() && !d.hash.isEmpty()) devices.put(d.id, d);
        }
    }

    private void save() throws IOException {
        ObjectNode root = M.createObjectNode();
        ArrayNode a = root.putArray("devices");
        for (Device d : devices.values()) {
            ObjectNode o = a.addObject();
            o.put("id", d.id);
            o.put("hash", d.hash);
            o.put("name", d.name);
            o.put("login", d.login);
            o.put("created", d.created);
            o.put("lastSeen", d.lastSeen);
            if (d.credId != null) {
                o.put("credId", d.credId);
                o.put("publicKey", d.publicKey);
                o.put("alg", d.alg);
                o.put("signCount", d.signCount);
            }
        }
        Files.createDirectories(dir);
        Path tmp = devicesFile.resolveSibling(devicesFile.getFileName() + ".tmp");
        Files.write(tmp, M.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
        ownerOnly(tmp);
        Files.move(tmp, devicesFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static void ownerOnly(Path p) {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // not a POSIX file system
        }
    }

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
