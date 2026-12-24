package com.flashsale.common;

import io.lettuce.core.ClientOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Limits and caching, for services that include spring-boot-starter-data-redis. */
@AutoConfiguration(after = DataRedisAutoConfiguration.class)
@ConditionalOnClass(StringRedisTemplate.class)
public class RedisSupportAutoConfiguration {

    @Bean
    RedisGuard redisGuard() {
        return new RedisGuard();
    }

    /** Fail at once while disconnected. The default is to queue commands until the connection returns. */
    @Bean
    LettuceClientOptionsBuilderCustomizer failFast() {
        return options -> options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty("flashsale.rate-limit.paths")
    @EnableConfigurationProperties(UserRateLimit.Settings.class)
    static class RateLimit {

        @Bean
        WebMvcConfigurer userRateLimit(StringRedisTemplate redis, RedisGuard guard, UserRateLimit.Settings settings,
                                       @Value("${spring.application.name}") String service) {
            return new WebMvcConfigurer() {
                @Override
                public void addInterceptors(InterceptorRegistry registry) {
                    registry.addInterceptor(new UserRateLimit(redis, guard, settings, service))
                            .addPathPatterns(settings.paths());
                }
            };
        }
    }
}
