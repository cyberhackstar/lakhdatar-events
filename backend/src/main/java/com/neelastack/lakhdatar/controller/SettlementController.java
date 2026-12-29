package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.security.UserPrincipal;
import com.neelastack.lakhdatar.service.SettlementService;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/finance/settlements")
@RequiredArgsConstructor
public class SettlementController {
    private final SettlementService settlements;

    @GetMapping
    public ResponseEntity<SettlementService.Report> report(@AuthenticationPrincipal UserPrincipal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(settlements.report(actor));
    }

    @PutMapping("/{id}/rate")
    public void rate(@AuthenticationPrincipal UserPrincipal actor,@PathVariable UUID id,
                     @Valid @RequestBody SettlementService.Rate rate) {
        settlements.rate(actor,id,rate);
    }

    @PostMapping("/{id}/payout")
    public void payout(@AuthenticationPrincipal UserPrincipal actor,@PathVariable UUID id,
                       @Valid @RequestBody SettlementService.Receipt receipt) {
        settlements.record(actor,id,receipt);
    }
}
