package com.asifanam.springredis.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.util.List;


@Service
@RequiredArgsConstructor
public class RateLimiter {

    private final StringRedisTemplate redisTemplate;
    private final RedisScript<List> rateLimitScript;

    private record  Decision(boolean allowed, int capacity, int refillPerSec){

    }

    public Decision check(String clientId, int capacity, int refillPerSec) {
        @SuppressWarnings("unchecked")
        List<Long> r = (List<Long>) redisTemplate.execute(
                rateLimitScript,
                List.of("trade:rl:" + clientId),
                String.valueOf(capacity),
                String.valueOf(refillPerSec),
                String.valueOf(System.currentTimeMillis()),
                "1");
        return null;
    }

}
