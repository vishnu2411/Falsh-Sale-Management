package com.flashsale.catalog;

import com.flashsale.common.RedisGuard;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Keeps each store's product list in Redis.
 *
 * <p>Deleting a cached list when stock changes is not enough: a slow reader could put an old list back just after. So
 * each store has a change number. A list is saved with the number read before the database was, and counts only while
 * the number is still the same. An old list can be put back, but nobody will believe it.
 */
@Component
class ProductCache {

    // In case Redis was down when a change should have raised the number.
    private static final long BELIEVED_FOR_MILLIS = 10_000;
    // Old lists are kept longer, to have something to show when the database is down.
    private static final Duration KEPT_FOR = Duration.ofMinutes(10);

    // One command for all stores. A pipeline would open a new connection every time.
    private static final RedisScript<Long> RAISE = RedisScript.of("""
            for _, key in ipairs(KEYS) do redis.call('INCR', key) end
            return #KEYS
            """, Long.class);

    /**
     * @param change the store's change number now. Pass it to save()
     * @param list   the saved list, or null
     * @param fresh  false if the list may be out of date
     */
    record Found(String change, String list, boolean fresh) {
    }

    private static final Found NOTHING = new Found(null, null, false);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;

    ProductCache(StringRedisTemplate redis, RedisGuard guard) {
        this.redis = redis;
        this.guard = guard;
    }

    Found find(String storeId) {
        return guard.call(() -> {
            var saved = redis.opsForValue().multiGet(Arrays.asList(changeKey(storeId), listKey(storeId)));
            var change = saved.get(0) == null ? "0" : saved.get(0);
            if (saved.get(1) == null) {
                return new Found(change, null, false);
            }
            // change number, time saved, list
            var parts = saved.get(1).split(" ", 3);
            boolean fresh = parts[0].equals(change)
                    && System.currentTimeMillis() - Long.parseLong(parts[1]) < BELIEVED_FOR_MILLIS;
            return new Found(change, parts[2], fresh);
        }, NOTHING);
    }

    /** @param change from find(), called before the list was read from the database */
    void save(String storeId, String change, String list) {
        if (change != null) {
            guard.call(() -> {
                redis.opsForValue().set(listKey(storeId), change + " " + System.currentTimeMillis() + " " + list,
                        KEPT_FOR);
                return true;
            }, false);
        }
    }

    /** Call after the change is committed. Any earlier, and a reader could save the old list under the new number. */
    void changed(Collection<String> storeIds) {
        if (!storeIds.isEmpty()) {
            guard.call(() -> redis.execute(RAISE, storeIds.stream().map(ProductCache::changeKey).toList()), 0L);
        }
    }

    private static String changeKey(String storeId) {
        return "products:change:" + storeId;
    }

    private static String listKey(String storeId) {
        return "products:list:" + storeId;
    }
}
