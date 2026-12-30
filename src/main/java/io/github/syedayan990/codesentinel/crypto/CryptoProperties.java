
package io.github.syedayan990.codesentinel.crypto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.crypto")
public record CryptoProperties(

        @NotBlank
        String tokenKey,

        @Min(1)
        int keyVersion

) {
}
