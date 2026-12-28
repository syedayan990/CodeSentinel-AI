package in.CodeSentinel.CodeSentinel_AI.github.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;

/**
 * Phase O2: the GitHub App's own JSON Web Token (RS256), used ONLY to look up an installation and to mint installation
 * tokens. Claims, as GitHub requires: {@code iat} 60 seconds in the past (clock drift), {@code exp} at most 10 minutes
 * after {@code iat} (we use 9), {@code iss} the App ID.
 *
 * <p>JDK only (no JOSE library): the header and claims are fixed, so a hand-built compact JWS is short and auditable.
 * The private key may be PKCS#1 ({@code BEGIN RSA PRIVATE KEY}, what GitHub hands out) or PKCS#8
 * ({@code BEGIN PRIVATE KEY}). Neither the key nor a JWT is ever logged or put in an exception message.
 */
public final class GitHubAppJwt {

    static final Duration BACKDATE = Duration.ofSeconds(60);
    static final Duration LIFETIME = Duration.ofMinutes(9);

    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private static final String HEADER = URL.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private final PrivateKey key;
    private final String appId;
    private final Clock clock;

    public GitHubAppJwt(PrivateKey key, String appId, Clock clock) {
        if (key == null || appId == null || !appId.matches("\\d{1,20}")) {
            throw new IllegalArgumentException("a GitHub App private key and a numeric App ID are required");
        }
        this.key = key;
        this.appId = appId;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** A fresh JWT: valid from 60 s ago for 9 minutes. */
    public String create() {
        long now = clock.instant().getEpochSecond();
        long iat = now - BACKDATE.toSeconds();
        long exp = iat + LIFETIME.toSeconds();
        String claims = "{\"iat\":" + iat + ",\"exp\":" + exp + ",\"iss\":\"" + appId + "\"}";
        String signingInput = HEADER + "." + URL.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        try {
            Signature rs256 = Signature.getInstance("SHA256withRSA");
            rs256.initSign(key);
            rs256.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + URL.encodeToString(rs256.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not sign the GitHub App JWT");   // no key material in the message
        }
    }

    /** Reads a PEM private key, PKCS#1 or PKCS#8. The message of a failure never contains the PEM text. */
    public static PrivateKey parsePrivateKey(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalArgumentException("the GitHub App private key is empty");
        }
        String text = pem.replace("\\n", "\n").strip();          // env vars often carry "\n" literally
        boolean pkcs1 = text.contains("BEGIN RSA PRIVATE KEY");
        String body = text.replaceAll("-----(BEGIN|END) [A-Z ]+-----", "").replaceAll("\\s+", "");
        byte[] der;
        try {
            der = Base64.getDecoder().decode(body);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the GitHub App private key is not valid PEM");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs1 ? pkcs1ToPkcs8(der) : der));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("the GitHub App private key could not be read (expected RSA, PKCS#1 or PKCS#8)");
        }
    }

    /** Wraps a PKCS#1 RSAPrivateKey in the PKCS#8 PrivateKeyInfo structure the JDK reads. */
    static byte[] pkcs1ToPkcs8(byte[] pkcs1) {
        byte[] algorithm = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,
                0x05, 0x00};                                                  // SEQUENCE { rsaEncryption OID, NULL }
        byte[] version = {0x02, 0x01, 0x00};                                  // INTEGER 0
        byte[] octets = derTlv(0x04, pkcs1);                                   // OCTET STRING { pkcs1 }
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        content.writeBytes(version);
        content.writeBytes(algorithm);
        content.writeBytes(octets);
        return derTlv(0x30, content.toByteArray());
    }

    private static byte[] derTlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = value.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0x82);
            out.write(len >> 8);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write(len >> 16);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.writeBytes(value);
        return out.toByteArray();
    }
}
