package com.asifanam.springredis.service;

import com.asifanam.springredis.repository.ScripRepository;
import com.asifanam.springredis.utility.record.PriceChangedEvent;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.NoSuchElementException;

@Service
@RequiredArgsConstructor
public class ScripAdminService {

    private final ScripRepository scripRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    public void updatePrice(String code, BigDecimal newPrice){
        int rows = scripRepository.updatePrice(code, newPrice);
        if(rows == 0){
            throw new NoSuchElementException("Scrip with code " + code + " not found");
        }
        eventPublisher.publishEvent(new PriceChangedEvent(code));
    }
}
