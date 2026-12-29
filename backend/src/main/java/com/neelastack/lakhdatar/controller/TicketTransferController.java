package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.service.ClientAddressService;
import com.neelastack.lakhdatar.service.TicketTransferService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/public/transfers")
@RequiredArgsConstructor
public class TicketTransferController {
    private final TicketTransferService transfers;
    private final ClientAddressService clients;
    public record Request(@NotNull UUID ticketId) {}
    public record Invite(@NotNull UUID token,@NotBlank @Email @Size(max=254) String email) {}
    public record Cancel(@NotNull UUID token) {}
    public record Accept(@NotNull UUID token,@NotBlank @Size(max=100) @Pattern(regexp="[^\\p{Cntrl}]+") String name) {}

    @PostMapping("/request")
    public void request(@Valid @RequestBody Request body,@RequestHeader("X-Ticket-Token") String credential,HttpServletRequest request) {
        transfers.request(body.ticketId(),credential,clients.resolve(request));
    }
    @PostMapping("/invite")
    public void invite(@Valid @RequestBody Invite body) { transfers.invite(body.token(),body.email().trim()); }
    @PostMapping("/cancel")
    public void cancel(@Valid @RequestBody Cancel body) { transfers.cancel(body.token()); }
    @PostMapping("/accept")
    public ResponseEntity<TicketTransferService.Pass> accept(@Valid @RequestBody Accept body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(transfers.accept(body.token(),body.name()));
    }
}
