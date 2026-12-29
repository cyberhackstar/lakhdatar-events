package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.service.ClientAddressService;
import com.neelastack.lakhdatar.service.GroupBookingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/public/groups")
@RequiredArgsConstructor
public class GroupBookingController {
    private final GroupBookingService groups;
    private final ClientAddressService clients;
    public record Create(@NotNull UUID eventId,@NotNull UUID ticketTypeId,@Min(2) @Max(10) int count) {}
    public record Open(@NotNull UUID invite) {}

    @PostMapping
    public ResponseEntity<GroupBookingService.Plan> create(@Valid @RequestBody Create body,HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            groups.create(body.eventId(),body.ticketTypeId(),body.count(),clients.resolve(request)));
    }

    @PostMapping("/view")
    public ResponseEntity<GroupBookingService.Plan> view(@Valid @RequestBody Open body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(groups.view(body.invite()));
    }
}
