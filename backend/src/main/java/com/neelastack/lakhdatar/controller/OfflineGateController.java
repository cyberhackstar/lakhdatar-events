package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.security.UserPrincipal;
import com.neelastack.lakhdatar.service.OfflineGateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/checkin")
@RequiredArgsConstructor
public class OfflineGateController {
    private final OfflineGateService gates;
    public record Context(@NotNull UUID eventId,@NotBlank @Size(max=80) String gate) {}

    @PostMapping("/attendance")
    public ResponseEntity<OfflineGateService.Attendance> attendance(@Valid @RequestBody Context input,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gates.attendance(input.eventId(),input.gate(),actor));
    }

    @PostMapping("/prepare")
    public ResponseEntity<OfflineGateService.Snapshot> prepare(@Valid @RequestBody OfflineGateService.Prepare input,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gates.prepare(input,actor));
    }

    @PostMapping("/sync")
    public OfflineGateService.Result sync(@Valid @RequestBody OfflineGateService.Entry input,
            @AuthenticationPrincipal UserPrincipal actor) {
        return gates.sync(input,actor);
    }
}
