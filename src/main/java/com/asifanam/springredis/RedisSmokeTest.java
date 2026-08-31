package com.asifanam.springredis;

import java.time.Duration;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisSmokeTest implements ApplicationRunner {

    private final StringRedisTemplate redis;

    @Override
    public void run(ApplicationArguments args) {
        redis.opsForValue().set("boot:ping", "ok", Duration.ofMinutes(1));
        log.info("Redis round-trip: {}", redis.opsForValue().get("boot:ping"));
    }
}
