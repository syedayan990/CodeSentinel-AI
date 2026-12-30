
package io.github.syedayan990.codesentinel.vault;

import io.github.syedayan990.codesentinel.crypto.EncryptedValue;
import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(
        name = "oauth_tokens",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uq_oauth_tokens_user_provider",
                        columnNames = {"user_id", "provider"}
                )
        }
)
public class OAuthToken {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "provider", nullable = false, length = 30)
    private String provider;

    @Column(name = "ciphertext", nullable = false)
    private byte[] ciphertext;

    @Column(name = "iv", nullable = false)
    private byte[] iv;

    @Column(name = "key_version", nullable = false)
    private int keyVersion;

    @Column(name = "scopes", columnDefinition = "text")
    private String scopes;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected OAuthToken() {
    }

    public OAuthToken(Long userId, String provider) {
        this.userId = userId;
        this.provider = provider;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }

    public void replace(
            EncryptedValue value,
            String scopes,
            Instant expiresAt
    ) {
        this.ciphertext = value.ciphertext();
        this.iv = value.iv();
        this.keyVersion = value.keyVersion();
        this.scopes = scopes;
        this.expiresAt = expiresAt;
    }

    public EncryptedValue toEncryptedValue() {
        return new EncryptedValue(
                ciphertext,
                iv,
                keyVersion
        );
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getProvider() {
        return provider;
    }

    public int getKeyVersion() {
        return keyVersion;
    }

    public String getScopes() {
        return scopes;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    @Override
    public String toString() {
        return "OAuthToken{" +
                "id=" + id +
                ", userId=" + userId +
                ", provider='" + provider + '\'' +
                ", keyVersion=" + keyVersion +
                '}';
    }
}
