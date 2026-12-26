package com.flashsale.ops;

import com.flashsale.common.Unauthorized;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.json.JsonMapper;

/** The AI tools can read every log, so shoppers' tokens do not open them. They have a token of their own. */
@Configuration(proxyBeanMethods = false)
class OpsSecurity {

    @Bean
    @Order(1)
    SecurityFilterChain toolsSecurity(HttpSecurity http, OpsProperties properties, JsonMapper json) throws Exception {
        return http
                // Everything else keeps the rules that all services share.
                .securityMatcher("/mcp", "/mcp/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests.anyRequest().access((user, request) ->
                        new AuthorizationDecision(allowed(request.getRequest().getHeader(HttpHeaders.AUTHORIZATION),
                                properties.token()))))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        new Unauthorized(json, "Send the operations token as 'Authorization: Bearer <token>'")))
                .build();
    }

    /** Without a configured token nobody gets in. */
    static boolean allowed(String header, String token) {
        // Takes equally long however much of the token is right, so it cannot be guessed piece by piece.
        return header != null && !token.isBlank() && MessageDigest.isEqual(
                header.getBytes(StandardCharsets.UTF_8), ("Bearer " + token).getBytes(StandardCharsets.UTF_8));
    }
}
