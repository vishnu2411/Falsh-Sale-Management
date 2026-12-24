package com.flashsale.common;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param tokenSecret   signs user tokens. Every service needs the same value
 * @param tokenLifetime how long a new token works
 * @param publicPaths   paths that need no user token
 */
@ConfigurationProperties("flashsale.auth")
public record AuthProperties(String tokenSecret, Duration tokenLifetime, List<String> publicPaths) {

    public AuthProperties {
        // HS256 needs a key of at least 256 bits. Refuse to start with a weak one.
        if (tokenSecret == null || tokenSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("AUTH_TOKEN_SECRET must be at least 32 bytes long");
        }
        publicPaths = publicPaths == null ? List.of() : List.copyOf(publicPaths);
    }
}
