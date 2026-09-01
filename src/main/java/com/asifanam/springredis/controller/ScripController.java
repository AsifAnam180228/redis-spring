package com.asifanam.springredis.controller;

import com.asifanam.springredis.service.ScripQueryService;
import com.asifanam.springredis.utility.record.ScripDto;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/scrips")
@RequiredArgsConstructor
public class ScripController {

    private final ScripQueryService scripQueryService;

    @GetMapping("/{code}")
    public ResponseEntity<ScripDto> getScrips(@PathVariable String code) {
        ScripDto dto = scripQueryService.getByCode(code.toUpperCase());

        return (dto != null) ? ResponseEntity.ok(dto) : ResponseEntity.notFound().build();
    }
}
