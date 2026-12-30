
package io.github.syedayan990.codesentinel.vault;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.crypto.AesGcmEncryptor;
import io.github.syedayan990.codesentinel.crypto.EncryptedValue;
import io.github.syedayan990.codesentinel.crypto.TokenDecryptionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class TokenVault {

    public static final String GITHUB = "github";

    private static final Logger log =
            LoggerFactory.getLogger(TokenVault.class);

    private final OAuthTokenRepository repository;
    private final AesGcmEncryptor encryptor;

    public TokenVault(
            OAuthTokenRepository repository,
            AesGcmEncryptor encryptor
    ) {
        this.repository = repository;
        this.encryptor = encryptor;
    }

    // Store encrypted OAuth token
    @Transactional
    public void store(
            Long userId,
            String provider,
            String accessToken,
            String scopes,
            Instant expiresAt
    ) {

        validateUserId(userId);

        String normalizedProvider = normalizeProvider(provider);

        if (accessToken == null || accessToken.isBlank()) {
            throw new IllegalArgumentException(
                    "Access token cannot be empty"
            );
        }

        // Encrypt token before database storage
        EncryptedValue encrypted = encryptor.encrypt(
                accessToken.getBytes(StandardCharsets.UTF_8),
                aad(userId, normalizedProvider)
        );

        // Update existing token or create a new record
        OAuthToken row = repository
                .findByUserIdAndProvider(userId, normalizedProvider)
                .orElseGet(() -> new OAuthToken(
                        userId,
                        normalizedProvider
                ));

        row.replace(encrypted, scopes, expiresAt);

        repository.save(row);

        log.info(
                "Stored {} OAuth token for userId={}, keyVersion={}",
                normalizedProvider,
                userId,
                encrypted.keyVersion()
        );
    }

    // Retrieve and decrypt OAuth token
    @Transactional(readOnly = true)
    public String getAccessToken(Long userId, String provider) {

        validateUserId(userId);

        String normalizedProvider = normalizeProvider(provider);

        OAuthToken row = repository
                .findByUserIdAndProvider(userId, normalizedProvider)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNAUTHORIZED,
                        "GITHUB_REAUTH_REQUIRED",
                        "No GitHub connection found. Please log in again."
                ));

        // Check token expiry
        if (row.getExpiresAt() != null
                && !row.getExpiresAt().isAfter(Instant.now())) {

            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "GITHUB_REAUTH_REQUIRED",
                    "GitHub access token has expired. Please reconnect."
            );
        }

        try {

            byte[] plaintext = encryptor.decrypt(
                    row.toEncryptedValue(),
                    aad(userId, normalizedProvider)
            );

            return new String(plaintext, StandardCharsets.UTF_8);

        } catch (TokenDecryptionException ex) {

            log.error(
                    "Token decryption failed for userId={}, " +
                            "provider={}, keyVersion={}",
                    userId,
                    normalizedProvider,
                    row.getKeyVersion()
            );

            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "GITHUB_REAUTH_REQUIRED",
                    "Stored GitHub credentials could not be read. Please reconnect."
            );
        }
    }

    private static void validateUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException(
                    "Invalid user ID"
            );
        }
    }

    private static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException(
                    "Provider cannot be empty"
            );
        }

        return provider.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The scopes GitHub granted to the stored token (as recorded at sign-in), without decrypting the token.
     * Empty when no token is stored. Used to decide whether private repositories may be listed.
     */
    @Transactional(readOnly = true)
    public Set<String> getScopes(Long userId, String provider) {
        validateUserId(userId);
        String normalizedProvider = normalizeProvider(provider);
        return repository
                .findByUserIdAndProvider(userId, normalizedProvider)
                .map(row -> parseScopes(row.getScopes()))
                .orElse(Set.of());
    }

    /** GitHub reports scopes separated by commas or spaces ("repo,read:user" or "repo read:user"). */
    static Set<String> parseScopes(String scopes) {
        if (scopes == null || scopes.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(scopes.split("[,\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    // Additional Authenticated Data
    private static byte[] aad(Long userId, String provider) {

        String aadValue =
                "oauth_token:" + userId + ":" + provider;

        return aadValue.getBytes(StandardCharsets.UTF_8);
    }
}
