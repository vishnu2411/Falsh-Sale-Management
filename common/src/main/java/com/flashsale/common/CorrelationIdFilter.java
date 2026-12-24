package com.flashsale.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

class CorrelationIdFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CorrelationIdFilter.class);
    private static final long SLOW_MILLIS = 3000;

    // The value goes into logs and events, so accept only short, harmless text from callers.
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var sent = request.getHeader(CorrelationId.HEADER);
        var id = sent != null && SAFE.matcher(sent).matches() ? sent : UUID.randomUUID().toString();
        response.setHeader(CorrelationId.HEADER, id);
        long start = System.nanoTime();
        try (var ignored = CorrelationId.use(id)) {
            chain.doFilter(request, response);
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            // Metrics count every request. The log keeps only those worth a look, or a spike would flood it.
            if (millis >= SLOW_MILLIS || response.getStatus() >= 500) {
                log.warn("{} {} answered {} after {} ms", request.getMethod(), request.getRequestURI(),
                        response.getStatus(), millis);
            }
        }
    }
}
