package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * Notifications on the phone when an agent finishes, through the browser's own push service
 * (Web Push): the page subscribes (its push endpoint and keys are kept here), and the server sends
 * each notification encrypted for that browser (RFC 8291, aes128gcm) and signed with this server's
 * key (VAPID, RFC 8292). Only the push service sees the request; it cannot read the text.
 * Keys and subscriptions live next to the access token ({@code ~/.aibrain}), readable only by the user.
 */
final class WebPush {

    private static final ObjectMapper M = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder D64 = Base64.getUrlDecoder();

    /** A browser that asked for notifications. */
    record Subscription(String endpoint, byte[] p256dh, byte[] auth) {}

    private final Path keyFile;
    private final Path subsFile;
    private final ECPrivateKey privateKey;
    private final byte[] publicKey;   // uncompressed point, 65 bytes
    private final List<Subscription> subs = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final PrintStream log;

    WebPush(Path dir, PrintStream log) throws Exception {
        this.log = log;
        Files.createDirectories(dir);
        keyFile = dir.resolve("web-push-key");
        subsFile = dir.resolve("web-push-subscriptions.json");
        if (Files.exists(keyFile)) {
            privateKey = (ECPrivateKey) KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(D64.decode(Files.readString(keyFile).strip())));
        } else {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            privateKey = (ECPrivateKey) kp.getPrivate();
            writePrivate(keyFile, B64.encodeToString(privateKey.getEncoded()));
        }
        publicKey = raw(publicFromPrivate(privateKey));
        if (Files.exists(subsFile)) {
            for (JsonNode n : M.readTree(Files.readString(subsFile))) {
                try {
                    subs.add(new Subscription(n.path("endpoint").asText(), D64.decode(n.path("p256dh").asText()),
                        D64.decode(n.path("auth").asText())));
                } catch (Exception ignore) {
                    // a broken entry: dropped at the next save
                }
            }
        }
    }

    /** The server's public key, for the page's pushManager.subscribe (base64url). */
    String publicKey() { return B64.encodeToString(publicKey); }

    synchronized int count() { return subs.size(); }

    /** Keep a browser's subscription (the JSON of PushSubscription.toJSON()). */
    synchronized void subscribe(JsonNode s) throws Exception {
        String endpoint = s.path("endpoint").asText("");
        URI u;
        try {
            u = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("endpoint de push invalid");
        }
        // Only the browsers' push services: the server POSTs to this address, so any other would let a
        // page make it send requests into this PC or its network. Localhost only for the tests.
        boolean loopback = "1".equals(System.getenv("AIBRAIN_WEB_PUSH_LOOPBACK")) && "http".equals(u.getScheme())
            && ("127.0.0.1".equals(u.getHost()) || "localhost".equals(u.getHost()));
        if (!loopback && !("https".equals(u.getScheme()) && u.getUserInfo() == null && pushService(u.getHost())
                && (u.getPort() == -1 || u.getPort() == 443)))
            throw new IllegalArgumentException("endpoint de push invalid (doar serviciile de push ale browserelor)");
        byte[] p256dh = D64.decode(s.path("keys").path("p256dh").asText(""));
        byte[] auth = D64.decode(s.path("keys").path("auth").asText(""));
        if (p256dh.length != 65 || p256dh[0] != 4 || auth.length != 16) throw new IllegalArgumentException("chei de push invalide");
        subs.removeIf(x -> x.endpoint().equals(endpoint));
        subs.add(new Subscription(endpoint, p256dh, auth));
        save();
    }

    /** Chrome/Android (FCM), Firefox, Edge (WNS), Safari (Apple). */
    static boolean pushService(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        return h.equals("fcm.googleapis.com") || h.equals("android.googleapis.com")
            || h.endsWith(".push.services.mozilla.com") || h.endsWith(".notify.windows.com")
            || h.equals("web.push.apple.com") || h.endsWith(".push.apple.com");
    }

    synchronized void unsubscribe(String endpoint) throws Exception {
        if (subs.removeIf(x -> x.endpoint().equals(endpoint))) save();
    }

    /** Send to every subscribed browser, in the background; gone subscriptions are dropped. */
    void notifyAll(String title, String body, String tag, String root, String topic) {
        List<Subscription> now;
        synchronized (this) { now = new ArrayList<>(subs); }
        if (now.isEmpty()) return;
        ObjectNode o = M.createObjectNode();
        o.put("title", title);
        o.put("body", body);
        o.put("tag", tag);
        if (root != null) o.put("root", root);
        if (topic != null && !topic.isEmpty()) o.put("topic", topic);
        byte[] payload = o.toString().getBytes(StandardCharsets.UTF_8);
        Thread t = new Thread(() -> {
            for (Subscription s : now) {
                try {
                    int status = send(s, payload);
                    if (status == 404 || status == 410) unsubscribe(s.endpoint());
                    else if (status >= 300) log.println("[web] notificare refuzată (" + status + ")");
                } catch (Exception e) {
                    log.println("[web] notificarea nu a plecat: " + e.getMessage());
                }
            }
        }, "aibrain-web-push");
        t.setDaemon(true);
        t.start();
    }

    int send(Subscription s, byte[] payload) throws Exception {
        URI u = URI.create(s.endpoint());
        String audience = u.getScheme() + "://" + u.getRawAuthority();
        HttpRequest req = HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(20))
            .header("TTL", "86400")
            .header("Urgency", "normal")
            .header("Content-Encoding", "aes128gcm")
            .header("Content-Type", "application/octet-stream")
            .header("Authorization", "vapid t=" + jwt(audience) + ", k=" + publicKey())
            .POST(HttpRequest.BodyPublishers.ofByteArray(encrypt(payload, s.p256dh(), s.auth())))
            .build();
        return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** VAPID token (RFC 8292): ES256 over the push service's origin, valid 12 hours. */
    String jwt(String audience) throws Exception {
        String header = B64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        ObjectNode c = M.createObjectNode();
        c.put("aud", audience);
        c.put("exp", System.currentTimeMillis() / 1000 + 12 * 3600);
        c.put("sub", "mailto:aibrain@localhost");
        String claims = B64.encodeToString(c.toString().getBytes(StandardCharsets.UTF_8));
        Signature sig = Signature.getInstance("SHA256withECDSAinP1363Format");
        sig.initSign(privateKey);
        sig.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
        return header + "." + claims + "." + B64.encodeToString(sig.sign());
    }

    /** RFC 8291 message encryption, one aes128gcm record (RFC 8188) with the sender key in its header. */
    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair as = g.generateKeyPair();
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return encrypt(plaintext, uaPublic, authSecret, as, salt);
    }

    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret, KeyPair as, byte[] salt) throws Exception {
        byte[] asPublic = raw((ECPublicKey) as.getPublic());
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(as.getPrivate());
        ka.doPhase(publicKey(uaPublic), true);
        byte[] ecdh = ka.generateSecret();
        byte[] prkKey = hmac(authSecret, ecdh);
        byte[] keyInfo = concat("WebPush: info".getBytes(StandardCharsets.US_ASCII), new byte[]{0}, uaPublic, asPublic, new byte[]{1});
        byte[] ikm = hmac(prkKey, keyInfo);
        byte[] prk = hmac(salt, ikm);
        byte[] cek = Arrays.copyOf(hmac(prk, concat("Content-Encoding: aes128gcm".getBytes(StandardCharsets.US_ASCII),
            new byte[]{0, 1})), 16);
        byte[] nonce = Arrays.copyOf(hmac(prk, concat("Content-Encoding: nonce".getBytes(StandardCharsets.US_ASCII),
            new byte[]{0, 1})), 12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] sealed = c.doFinal(concat(plaintext, new byte[]{2}));   // 2: the last (only) record, no padding
        ByteBuffer head = ByteBuffer.allocate(16 + 4 + 1 + asPublic.length);
        head.put(salt).putInt(4096).put((byte) asPublic.length).put(asPublic);
        return concat(head.array(), sealed);
    }

    static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.writeBytes(p);
        return b.toByteArray();
    }

    static ECParameterSpec p256() throws Exception {
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        return p.getParameterSpec(ECParameterSpec.class);
    }

    /** An uncompressed P-256 point (0x04 || x || y) as a public key. */
    static ECPublicKey publicKey(byte[] raw) throws Exception {
        if (raw.length != 65 || raw[0] != 4) throw new IllegalArgumentException("cheie publică invalidă");
        ECPoint w = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)), new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, p256()));
    }

    static byte[] raw(ECPublicKey k) {
        byte[] out = new byte[65];
        out[0] = 4;
        put32(k.getW().getAffineX(), out, 1);
        put32(k.getW().getAffineY(), out, 33);
        return out;
    }

    private static void put32(BigInteger v, byte[] out, int at) {
        byte[] b = v.toByteArray();
        int n = Math.min(b.length, 32);
        System.arraycopy(b, b.length - n, out, at + 32 - n, n);
    }

    /** The public key of a P-256 private key: d·G. */
    static ECPublicKey publicFromPrivate(ECPrivateKey k) throws Exception {
        ECParameterSpec spec = k.getParams();
        ECPoint g = spec.getGenerator();
        BigInteger p = ((java.security.spec.ECFieldFp) spec.getCurve().getField()).getP();
        BigInteger a = spec.getCurve().getA();
        ECPoint r = ECPoint.POINT_INFINITY, q = g;
        BigInteger d = k.getS();
        for (int i = 0; i < d.bitLength(); i++) {
            if (d.testBit(i)) r = add(r, q, p, a);
            q = add(q, q, p, a);
        }
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(r, spec));
    }

    private static ECPoint add(ECPoint x, ECPoint y, BigInteger p, BigInteger a) {
        if (x.equals(ECPoint.POINT_INFINITY)) return y;
        if (y.equals(ECPoint.POINT_INFINITY)) return x;
        BigInteger x1 = x.getAffineX(), y1 = x.getAffineY(), x2 = y.getAffineX(), y2 = y.getAffineY();
        BigInteger l;
        if (x1.equals(x2)) {
            if (!y1.equals(y2) || y1.signum() == 0) return ECPoint.POINT_INFINITY;
            l = x1.pow(2).multiply(BigInteger.valueOf(3)).add(a).multiply(y1.shiftLeft(1).modInverse(p)).mod(p);
        } else {
            l = y2.subtract(y1).multiply(x2.subtract(x1).modInverse(p)).mod(p);
        }
        BigInteger x3 = l.pow(2).subtract(x1).subtract(x2).mod(p);
        BigInteger y3 = l.multiply(x1.subtract(x3)).subtract(y1).mod(p);
        return new ECPoint(x3, y3);
    }

    private synchronized void save() throws Exception {
        ArrayNode a = M.createArrayNode();
        for (Subscription s : subs)
            a.addObject().put("endpoint", s.endpoint()).put("p256dh", B64.encodeToString(s.p256dh()))
                .put("auth", B64.encodeToString(s.auth()));
        writePrivate(subsFile, a.toString());
    }

    /** Write a file only the user can read (the key signs notifications; endpoints identify browsers). */
    private static void writePrivate(Path file, String text) throws Exception {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, text);
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignore) {
            // not a POSIX file system
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }
}
