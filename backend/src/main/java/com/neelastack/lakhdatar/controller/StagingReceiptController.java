package com.neelastack.lakhdatar.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Only signed, successfully processed events can satisfy the disposable staging checkout. */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "APP_ENV", havingValue = "staging")
public class StagingReceiptController {
    private final JdbcTemplate jdbc;

    public record Receipts(boolean captured, boolean refunded) {}

    @GetMapping("/api/v1/admin/qualification/razorpay/{orderId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Receipts> receipts(@PathVariable UUID orderId) {
        var result = jdbc.queryForObject("""
                select coalesce(bool_or(w.event_type = 'payment.captured'
                    and w.payload #>> '{payload,payment,entity,order_id}' = p.provider_order_id
                    and w.payload #>> '{payload,payment,entity,id}' = p.provider_payment_id), false),
                       coalesce(bool_or(w.event_type = 'refund.processed'
                    and w.payload #>> '{payload,refund,entity,payment_id}' = p.provider_payment_id
                    and w.payload #>> '{payload,refund,entity,amount}' = '10000'), false)
                from orders o join events e on e.id = o.event_id
                join payments p on p.order_id = o.id
                join payment_webhook_events w on w.provider = p.provider
                where o.public_id = ? and e.slug like 'rzptest-%'
                  and p.provider = 'RAZORPAY' and p.amount_minor = 10000 and p.currency = 'INR'
                  and w.processed and w.received_at > current_timestamp - interval '1 hour'
                  and w.event_type in ('payment.captured', 'refund.processed')
                """, (rs, row) -> new Receipts(rs.getBoolean(1), rs.getBoolean(2)), orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
