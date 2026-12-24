package com.flashsale.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Limits how fast one user can send requests that change something. It counts users, not network addresses, because
 * many people can share one address.
 *
 * <p>Each user has a bucket of tokens. A request takes one, and they flow back at a steady rate. That allows a short
 * burst, such as a few impatient clicks, but not a script that never stops.
 */
class UserRateLimit implements HandlerInterceptor {

    /** @param burst the size of the bucket. 0 turns the limit off */
    @ConfigurationProperties("flashsale.rate-limit")
    record Settings(List<String> paths, int burst, int perSecond) {
    }

    // One script, so that two requests at the same moment cannot both take the last token. Redis's own clock is used,
    // so the services' clocks do not matter. Returns 0, or the milliseconds until the next token.
    private static final RedisScript<Long> TAKE = RedisScript.of("""
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            local burst, rate = tonumber(ARGV[1]), tonumber(ARGV[2]) / 1000
            local saved = redis.call('HMGET', KEYS[1], 'tokens', 'at')
            local tokens = burst
            if saved[1] then
              tokens = math.min(burst, tonumber(saved[1]) + (now - tonumber(saved[2])) * rate)
            end
            local wait = 0
            if tokens >= 1 then tokens = tokens - 1 else wait = math.ceil((1 - tokens) / rate) end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'at', now)
            redis.call('PEXPIRE', KEYS[1], math.ceil(burst / rate) + 1000)
            return wait
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;
    private final Settings settings;
    private final String service;

    UserRateLimit(StringRedisTemplate redis, RedisGuard guard, Settings settings, String service) {
        this.redis = redis;
        this.guard = guard;
        this.settings = settings;
        this.service = service;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var user = request.getUserPrincipal();
        if (user == null || settings.burst() == 0 || !HttpMethod.POST.matches(request.getMethod())) {
            return true;
        }
        var key = "limit:" + service + ":" + user.getName();
        long wait = guard.call(() -> redis.execute(TAKE, List.of(key), String.valueOf(settings.burst()),
                String.valueOf(settings.perSecond())), 0L);
        if (wait > 0) {
            throw BusyException.tooFast(Math.ceilDiv(wait, Duration.ofSeconds(1).toMillis()));
        }
        return true;
    }
}
