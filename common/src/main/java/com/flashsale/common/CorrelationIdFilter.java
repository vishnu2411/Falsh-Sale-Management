package com.flashsale.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

class CorrelationIdFilter extends OncePerRequestFilter {

    // The value goes into logs and events, so accept only short, harmless text from callers.
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var sent = request.getHeader(CorrelationId.HEADER);
        var id = sent != null && SAFE.matcher(sent).matches() ? sent : UUID.randomUUID().toString();
        response.setHeader(CorrelationId.HEADER, id);
        try (var ignored = MDC.putCloseable(CorrelationId.LOG_KEY, id)) {
            chain.doFilter(request, response);
        }
    }
}
