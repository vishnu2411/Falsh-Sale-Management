package com.flashsale.inventory;

import com.flashsale.common.BusyException;
import com.flashsale.common.ProductKey;
import com.flashsale.common.RedisGuard;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * A fair queue for a product that too many people want at once. It opens when the crowd inside grows too big and
 * closes when nobody is left waiting and the crowd has halved.
 *
 * <p>Everyone who arrives gets a ticket number. The number being served rises at a steady rate. A user whose number
 * has not come up gets 429 with their place and when to return, and keeps the same ticket until then.
 *
 * <p>Tickets are in Redis. Without Redis the room lets everyone in, and ReservationQueue still limits the crowd.
 */
@Component
class WaitingRoom implements MeterBinder {

    /**
     * @param opensAt        how many requests for one product may wait before the room opens
     * @param admitPerSecond how many people it lets in each second
     */
    @ConfigurationProperties("flashsale.waiting-room")
    record Settings(int opensAt, int admitPerSecond) {
    }

    private static final Logger log = LoggerFactory.getLogger(WaitingRoom.class);
    private static final long LONGEST_WAIT_SECONDS = Duration.ofSeconds(30).toSeconds();

    // Returns the caller's place, or 0 to come in, or -1 to come in when nobody else is waiting.
    private static final RedisScript<Long> ENTER = RedisScript.of("""
            local room, user, rate = KEYS[1], 'user:' .. ARGV[1], tonumber(ARGV[2])
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            local saved = redis.call('HMGET', room, 'opened', 'last', user)
            local opened, last, ticket = tonumber(saved[1] or now), tonumber(saved[2] or 0), tonumber(saved[3])
            local serving = math.floor((now - opened) * rate / 1000)
            if not ticket then
              -- A quiet minute must not save up places for a sudden crowd. Keep a tenth of a second's worth at most.
              local spare = math.ceil(rate / 10)
              if serving - last > spare then
                opened = now - math.floor((last + spare) * 1000 / rate)
                serving = last + spare
              end
              last = last + 1
              ticket = last
              redis.call('HSET', room, 'opened', opened, 'last', last, user, ticket)
            end
            -- Longer than the longest wait we ask for, so a place is not lost while its owner is away.
            redis.call('PEXPIRE', room, 120000)
            if ticket > serving then return ticket - serving end
            redis.call('HDEL', room, user)
            if last <= serving then return -1 end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;
    private final Settings settings;
    private final Set<ProductKey> open = ConcurrentHashMap.newKeySet();

    WaitingRoom(StringRedisTemplate redis, RedisGuard guard, Settings settings) {
        this.redis = redis;
        this.guard = guard;
        this.settings = settings;
    }

    @Override
    public void bindTo(MeterRegistry meters) {
        meters.gaugeCollectionSize("flashsale.waiting.rooms.open", Tags.empty(), open);
    }

    /**
     * Returns if the user may go on.
     *
     * @param crowd how many requests for the product are waiting right now
     */
    void enter(ProductKey product, String userId, int crowd) {
        boolean crowded = crowd >= settings.opensAt();
        // Redis is not asked at all for an ordinary product.
        if (!crowded && !open.contains(product)) {
            return;
        }
        if (open.add(product)) {
            log.info("The waiting room for {} is open", product.eventKey());
        }
        long place = guard.call(() -> redis.execute(ENTER, List.of("room:" + product.eventKey()), userId,
                String.valueOf(settings.admitPerSecond())), -1L);
        if (place > 0) {
            throw BusyException.waitingRoom(place,
                    Math.clamp(Math.ceilDiv(place, settings.admitPerSecond()), 1, LONGEST_WAIT_SECONDS));
        }
        // Well below the opening mark, or it would open and close again and again.
        if (place < 0 && crowd <= settings.opensAt() / 2 && open.remove(product)) {
            log.info("The waiting room for {} is closed", product.eventKey());
        }
    }
}
