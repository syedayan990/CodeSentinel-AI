package in.CodeSentinel.CodeSentinel_AI.observability;

import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Part 12: Micrometer wiring. Spring Boot applies every {@link MeterFilter} bean to the auto-configured registries
 * before meters are created. The common {@code application} tag is set in {@code application.yml}
 * ({@code management.metrics.tags.application}); {@link ObservabilityProperties} is registered by the
 * application's {@code @ConfigurationPropertiesScan}.
 */
@Configuration(proxyBeanMethods = false)
public class ObservabilityConfiguration {

    /** Caps distinct {@code user} tag values on {@code codesentinel.*} meters (overflow becomes {@code other}). */
    @Bean
    MeterFilter codesentinelUserTagLimiter(ObservabilityProperties props) {
        return new UserTagLimiter(props.maxUserTagValues());
    }
}
