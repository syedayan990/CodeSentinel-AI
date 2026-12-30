
package io.github.syedayan990.codesentinel.vault;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface OAuthTokenRepository
        extends JpaRepository<OAuthToken, Long> {

    Optional<OAuthToken> findByUserIdAndProvider(
            Long userId,
            String provider
    );
}
