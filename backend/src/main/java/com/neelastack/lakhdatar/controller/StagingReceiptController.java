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

    // Historical evidence is bound to an exact staging run, order and completed provider refund.
    // The one-hour gate for fresh checkout qualification above is intentionally separate.
    @GetMapping("/api/v1/admin/qualification/razorpay/history/{run}/{orderId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Receipts> history(@PathVariable String run, @PathVariable UUID orderId) {
        if (!run.matches("[1-9][0-9]{0,18}-[1-9][0-9]{0,5}")) return ResponseEntity.notFound().build();
        var rows = jdbc.query("""
                select exists(select 1 from payment_webhook_events w
                      where w.provider=p.provider and w.processed and w.event_type='payment.captured'
                        and w.received_at >= o.created_at
                        and w.payload #>> '{payload,payment,entity,order_id}'=p.provider_order_id
                        and w.payload #>> '{payload,payment,entity,id}'=p.provider_payment_id),
                       exists(select 1 from payment_webhook_events w join refunds r
                           on r.provider_refund_id=w.payload #>> '{payload,refund,entity,id}'
                      where r.payment_id=p.id and r.status='COMPLETED' and r.amount_minor=p.amount_minor
                        and w.provider=p.provider and w.processed and w.event_type='refund.processed'
                        and w.received_at >= o.created_at
                        and w.payload #>> '{payload,refund,entity,payment_id}'=p.provider_payment_id
                        and w.payload #>> '{payload,refund,entity,amount}'='10000')
                from orders o join events e on e.id=o.event_id join payments p on p.order_id=o.id
                where current_database()='lakhdatar_staging' and o.public_id=? and e.slug=? and e.name=?
                  and p.provider='RAZORPAY' and p.currency='INR' and p.amount_minor=10000
                  and p.provider_payment_id is not null
                limit 2
                """, (rs, n) -> new Receipts(rs.getBoolean(1), rs.getBoolean(2)), orderId,
                "rzptest-" + run, "Enterprise E2E " + run);
        if (rows.size() != 1) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows.getFirst());
    }
}
