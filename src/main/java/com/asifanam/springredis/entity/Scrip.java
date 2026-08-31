package com.asifanam.springredis.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "scrip")
@Getter
@Setter
@NoArgsConstructor
public class Scrip {
    @Id
    @Column(name = "code")
    private String code;
    @Column(name = "name")
    private String name;
    @Column(name = "sector")
    private String sector;
    @Column(name = "last_price")
    private Double lastPrice;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;


}
