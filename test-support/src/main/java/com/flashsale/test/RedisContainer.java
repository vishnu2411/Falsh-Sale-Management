package com.flashsale.test;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;

/** A real Redis, the same version as in production. Tests without it also show that services work without Redis. */
@TestConfiguration(proxyBeanMethods = false)
public class RedisContainer {

    @Bean
    @ServiceConnection("redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    }

    /** Makes Redis hang, which is worse for callers than a refused connection. */
    public static void whileHanging(GenericContainer<?> redis, Runnable test) {
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            test.run();
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }
}
