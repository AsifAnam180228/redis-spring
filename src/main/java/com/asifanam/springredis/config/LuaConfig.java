package com.asifanam.springredis.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;


@Configuration
public class LuaConfig {
    @Bean
    public RedisScript<List> rateLimitScript(){
        return RedisScript.of(new ClassPathResource("lua/rate_limit.lua"), List.class);

    }
}
