package com.asifanam.springredis.config;

import com.asifanam.springredis.utility.record.PriceChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Objects;

import static com.asifanam.springredis.config.CacheConfig.SCRIP_CACHE;

@Service
@RequiredArgsConstructor
@Slf4j
public class CacheInvalidationListener {

    private final CacheManager cacheManager;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onPriceChanged(PriceChangedEvent event){
    Objects.requireNonNull(cacheManager.getCache(SCRIP_CACHE)).evict(event.scripCode());
    log.debug("evicting cache for scrip code: {}", event.scripCode());
    }
}
