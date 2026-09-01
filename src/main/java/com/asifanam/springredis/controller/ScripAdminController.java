package com.asifanam.springredis.controller;

import com.asifanam.springredis.service.ScripAdminService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping("/api/admin/scrips")
@RequiredArgsConstructor
public class ScripAdminController {

    private final ScripAdminService scripAdminService;

    @PatchMapping("/{code}/price")
    public ResponseEntity<String> updatePrice(@PathVariable String code, @RequestParam BigDecimal value) {
        scripAdminService.updatePrice(code.toUpperCase(), value);
        return ResponseEntity.ok("Price updated successfully");
    }
}
