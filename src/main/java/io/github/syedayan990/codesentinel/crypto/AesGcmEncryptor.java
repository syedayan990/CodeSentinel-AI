
package io.github.syedayan990.codesentinel.crypto;

import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

@Component
public class AesGcmEncryptor {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String ALGORITHM = "AES";

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int AES_KEY_BYTES = 32;

    private final SecretKey key;
    private final int keyVersion;
    private final SecureRandom random = new SecureRandom();

    public AesGcmEncryptor(CryptoProperties props) {

        this.keyVersion = props.keyVersion();

        if (keyVersion < 1) {
            throw new IllegalStateException(
                    "TOKEN_ENC_KEY_VERSION must be at least 1"
            );
        }

        String rawKey = props.tokenKey() == null
                ? ""
                : props.tokenKey().trim();

        byte[] keyBytes;

        try {
            keyBytes = Base64.getDecoder().decode(rawKey);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "TOKEN_ENC_KEY must be valid Base64", ex
            );
        }

        if (keyBytes.length != AES_KEY_BYTES) {
            Arrays.fill(keyBytes, (byte) 0);

            throw new IllegalStateException(
                    "TOKEN_ENC_KEY must decode to exactly 32 bytes"
            );
        }

        try {
            this.key = new SecretKeySpec(keyBytes, ALGORITHM);
        } finally {
            Arrays.fill(keyBytes, (byte) 0);
        }
    }

    // Encrypt plaintext using AES-256-GCM
    public EncryptedValue encrypt(byte[] plaintext, byte[] aad) {

        Objects.requireNonNull(plaintext, "Plaintext cannot be null");
        Objects.requireNonNull(aad, "AAD cannot be null");

        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);

            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    key,
                    new GCMParameterSpec(TAG_BITS, iv)
            );

            cipher.updateAAD(aad);

            byte[] ciphertext = cipher.doFinal(plaintext);

            return new EncryptedValue(
                    ciphertext,
                    iv,
                    keyVersion
            );

        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Encryption failed", ex);
        }
    }

    // Decrypt ciphertext using AES-256-GCM
    public byte[] decrypt(EncryptedValue value, byte[] aad) {

        Objects.requireNonNull(value, "Encrypted value cannot be null");
        Objects.requireNonNull(aad, "AAD cannot be null");

        if (value.keyVersion() != keyVersion) {
            throw new TokenDecryptionException(
                    "Unsupported encryption key version"
            );
        }

        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);

            cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    new GCMParameterSpec(TAG_BITS, value.iv())
            );

            cipher.updateAAD(aad);

            return cipher.doFinal(value.ciphertext());

        } catch (GeneralSecurityException ex) {
            throw new TokenDecryptionException(
                    "Token decryption failed: invalid key or encrypted data",
                    ex
            );
        }
    }
}
