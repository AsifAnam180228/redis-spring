package com.asifanam.springredis.utility.record;

import com.asifanam.springredis.entity.Scrip;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

public record ScripDto(String code, String name, String sector,
                       BigDecimal lastPrice, LocalDateTime updatedAt) implements Serializable {
    public static ScripDto from(Scrip s){
        return new ScripDto(s.getCode(), s.getName(), s.getSector(), BigDecimal.valueOf(s.getLastPrice()), s.getUpdatedAt());
    }

}
