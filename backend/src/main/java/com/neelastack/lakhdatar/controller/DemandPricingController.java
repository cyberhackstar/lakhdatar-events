package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.security.UserPrincipal;
import com.neelastack.lakhdatar.service.DemandPricingService;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/events/{event}/pricing/{section}")
@RequiredArgsConstructor
public class DemandPricingController {
    private final DemandPricingService pricing;

    @GetMapping
    public ResponseEntity<DemandPricingService.Dashboard> read(@PathVariable UUID event,@PathVariable UUID section,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(pricing.read(event,section,actor));
    }

    @PutMapping
    public void save(@PathVariable UUID event,@PathVariable UUID section,
            @Valid @RequestBody DemandPricingService.Change change,@AuthenticationPrincipal UserPrincipal actor) {
        pricing.save(event,section,change,actor);
    }
}
