package com.flashsale.common;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

/**
 * Keeps Redis optional. Redis here only saves work, so when it fails we carry on without it. After a failure it is
 * left alone for a second, or every request would wait for its own timeout.
 */
public class RedisGuard implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(RedisGuard.class);
    private static final long PAUSE = TimeUnit.SECONDS.toNanos(1);

    private volatile long failedAt = System.nanoTime() - PAUSE;
    private volatile boolean failing;

    @Override
    public void bindTo(MeterRegistry meters) {
        meters.gauge("flashsale.redis.working", this, it -> it.failing ? 0 : 1);
    }

    /** @return what Redis said, or the fallback if it cannot be asked */
    public <T> T call(Supplier<T> work, T fallback) {
        if (System.nanoTime() - failedAt < PAUSE) {
            return fallback;
        }
        try {
            var result = work.get();
            if (failing) {
                failing = false;
                log.info("Redis is back");
            }
            return result;
        } catch (DataAccessException e) {
            // Only what Redis or the connection to it reports. A mistake in our own code must stay visible.
            failedAt = System.nanoTime();
            if (!failing) {
                failing = true;
                log.warn("Redis is not available. Carrying on without it: {}", e.toString());
            }
            return fallback;
        }
    }
}
