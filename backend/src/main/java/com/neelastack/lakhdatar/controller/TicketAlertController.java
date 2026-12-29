package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.service.ClientAddressService;
import com.neelastack.lakhdatar.service.TicketAlertService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/public/ticket-alerts")
@RequiredArgsConstructor
public class TicketAlertController {
    private final TicketAlertService alerts;
    private final ClientAddressService clients;
    public record Join(@NotNull UUID ticketTypeId, @NotBlank @Email @Size(max=254) String email) {}
    public record Action(@NotNull UUID token, @NotNull Boolean confirm) {}

    @PostMapping @ResponseStatus(HttpStatus.ACCEPTED)
    public void join(@Valid @RequestBody Join body, HttpServletRequest request) {
        alerts.join(body.ticketTypeId(),body.email(),clients.resolve(request));
    }

    @PostMapping("/manage") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void manage(@Valid @RequestBody Action action) {
        alerts.manage(action.token(),action.confirm());
    }
}
