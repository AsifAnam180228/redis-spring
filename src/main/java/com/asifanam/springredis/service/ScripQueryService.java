package com.asifanam.springredis.service;

import com.asifanam.springredis.repository.ScripRepository;
import com.asifanam.springredis.utility.record.ScripDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

import static com.asifanam.springredis.config.CacheConfig.SCRIP_CACHE;

@Service
@RequiredArgsConstructor
@Slf4j
public class ScripQueryService {
    private final ScripRepository scripRepository;
    private final RedisTemplate<String, Object> redisTemplate;

    private static final Duration TTL = Duration.ofMinutes(10);
    private static final String NULL_MARKER = "__NULL__";

    private String key(String code) {
        return "trade:scrip:v1:" + code;
    }

    public ScripDto findByCode(String code){
        String k = key(code);
        Object cached = redisTemplate.opsForValue().get(k);
        if (cached != null) {
            log.debug("Cache hit for code: {}", code);
            return  (NULL_MARKER.equals(cached)) ? null :(ScripDto) cached;
        }

        log.debug("Cache miss for code: {}", code);

        ScripDto dto = scripRepository.findByCodeSlow(code)
                .map(ScripDto::from)
                .orElse(null);

        if(dto == null){
            redisTemplate.opsForValue().set(k, NULL_MARKER, Duration.ofSeconds(30));
        }
        else {
            redisTemplate.opsForValue().set(k, dto, jitter(TTL));
        }

        return dto;
    }

    private Duration jitter(Duration base) {
        long ms = base.toMillis();
        return Duration.ofMillis(ms + ThreadLocalRandom.current().nextLong(ms/10));
    }
    @Cacheable(cacheNames = SCRIP_CACHE, key = "#code", sync = true)
    public ScripDto getByCode(String code){
        return scripRepository.findByCodeSlow(code).map(ScripDto::from).orElse(null);
    }


}
