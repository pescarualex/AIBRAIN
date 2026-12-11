package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * The phone's passkey (WebAuthn, fingerprint or screen lock), checked here without a library.
 *
 * <p>Registration takes the public key from the browser ({@code AuthenticatorAttestationResponse.
 * getPublicKey()}, an SPKI key) with attestation "none": the device registering it has already
 * proven itself (one-time pairing code, Tailscale account). Every unlock is then a signature by that
 * key over the authenticator data and the hash of the client data, which carries the server's
 * one-time challenge and this site's origin. The user must have been verified (fingerprint or
 * PIN, flag UV), not only present.
 */
final class Passkey {

    private static final ObjectMapper M = new ObjectMapper();
    static final int ES256 = -7, RS256 = -257, EDDSA = -8;
    private static final int UP = 0x01, UV = 0x04, AT = 0x40;

    /** The checked result of a registration. */
    record Registered(String credId, String publicKey, int alg, long signCount) {}

    static final class Refused extends Exception {
        Refused(String message) { super(message); }
    }

    private Passkey() {}

    /**
     * Check a registration: {@code id}, {@code clientDataJSON}, {@code authenticatorData},
     * {@code publicKey} (SPKI) and {@code alg}, all base64url, from navigator.credentials.create.
     */
    static Registered register(JsonNode body, String rpId, String origin, String challenge) throws Refused {
        byte[] credId = b64(body, "id");
        clientData(b64(body, "clientDataJSON"), "webauthn.create", origin, challenge);
        byte[] auth = b64(body, "authenticatorData");
        long count = authData(auth, rpId);
        if ((auth[32] & AT) == 0 || auth.length < 55) throw new Refused("datele autentificatorului nu conțin cheia");
        int len = ((auth[53] & 0xff) << 8) | (auth[54] & 0xff);
        if (auth.length < 55 + len || !Arrays.equals(Arrays.copyOfRange(auth, 55, 55 + len), credId))
            throw new Refused("cheia înregistrată nu e cea anunțată");
        int alg = body.path("alg").asInt(0);
        byte[] spki = b64(body, "publicKey");
        key(spki, alg);   // a key Java can use for this algorithm
        return new Registered(enc(credId), enc(spki), alg, count);
    }

    /**
     * Check an unlock: {@code id}, {@code clientDataJSON}, {@code authenticatorData} and
     * {@code signature} from navigator.credentials.get. Returns the new signature counter.
     */
    static long verify(JsonNode body, String rpId, String origin, String challenge,
                       String credId, String publicKey, int alg, long lastCount) throws Refused {
        if (!MessageDigest.isEqual(enc(b64(body, "id")).getBytes(StandardCharsets.UTF_8), credId.getBytes(StandardCharsets.UTF_8)))
            throw new Refused("alt passkey decât cel al acestui dispozitiv");
        byte[] clientJson = b64(body, "clientDataJSON");
        clientData(clientJson, "webauthn.get", origin, challenge);
        byte[] auth = b64(body, "authenticatorData");
        long count = authData(auth, rpId);
        byte[] signed = concat(auth, sha256(clientJson));
        try {
            Signature s = Signature.getInstance(switch (alg) {
                case ES256 -> "SHA256withECDSA";
                case RS256 -> "SHA256withRSA";
                case EDDSA -> "Ed25519";
                default -> throw new Refused("algoritm necunoscut: " + alg);
            });
            s.initVerify(key(Base64.getUrlDecoder().decode(publicKey), alg));
            s.update(signed);
            if (!s.verify(b64(body, "signature"))) throw new Refused("semnătură greșită");
        } catch (Refused e) {
            throw e;
        } catch (Exception e) {
            throw new Refused("semnătură greșită");
        }
        // A counter that does not grow means a copied key (authenticators that keep none send 0 always).
        if ((count != 0 || lastCount != 0) && count <= lastCount)
            throw new Refused("contorul passkey-ului nu a crescut (cheie copiată?)");
        return count;
    }

    private static void clientData(byte[] json, String type, String origin, String challenge) throws Refused {
        JsonNode c;
        try {
            c = M.readTree(json);
        } catch (Exception e) {
            throw new Refused("clientDataJSON invalid");
        }
        if (!type.equals(c.path("type").asText())) throw new Refused("tip greșit: " + c.path("type").asText());
        if (challenge == null || !MessageDigest.isEqual(challenge.getBytes(StandardCharsets.UTF_8),
                c.path("challenge").asText("").getBytes(StandardCharsets.UTF_8)))
            throw new Refused("provocare greșită sau expirată: reîncearcă");
        if (!origin.equals(c.path("origin").asText())) throw new Refused("altă origine: " + c.path("origin").asText());
        if (c.path("crossOrigin").asBoolean(false)) throw new Refused("cerere dintr-un cadru străin");
    }

    /** Checks the RP id hash and the UP + UV flags; returns the signature counter. */
    private static long authData(byte[] auth, String rpId) throws Refused {
        if (auth.length < 37) throw new Refused("datele autentificatorului sunt prea scurte");
        if (!MessageDigest.isEqual(Arrays.copyOf(auth, 32), sha256(rpId.getBytes(StandardCharsets.UTF_8))))
            throw new Refused("passkey pentru alt site");
        if ((auth[32] & UP) == 0) throw new Refused("utilizatorul nu a confirmat");
        if ((auth[32] & UV) == 0) throw new Refused("fără amprentă sau PIN (verificarea utilizatorului lipsește)");
        return ((auth[33] & 0xffL) << 24) | ((auth[34] & 0xffL) << 16) | ((auth[35] & 0xffL) << 8) | (auth[36] & 0xffL);
    }

    private static PublicKey key(byte[] spki, int alg) throws Refused {
        try {
            return KeyFactory.getInstance(switch (alg) {
                case ES256 -> "EC";
                case RS256 -> "RSA";
                case EDDSA -> "Ed25519";
                default -> throw new Refused("algoritm nesuportat: " + alg);
            }).generatePublic(new X509EncodedKeySpec(spki));
        } catch (Refused e) {
            throw e;
        } catch (Exception e) {
            throw new Refused("cheie publică invalidă");
        }
    }

    private static byte[] b64(JsonNode body, String field) throws Refused {
        String s = body.path(field).asText("");
        if (s.isEmpty()) throw new Refused("lipsește " + field);
        try {
            return Base64.getUrlDecoder().decode(s.replace('+', '-').replace('/', '_').replace("=", ""));
        } catch (IllegalArgumentException e) {
            throw new Refused(field + " nu e base64url");
        }
    }

    static String enc(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
