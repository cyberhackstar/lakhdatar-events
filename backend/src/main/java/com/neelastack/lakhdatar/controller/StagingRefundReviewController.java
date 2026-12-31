package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.config.AppProperties;
import com.neelastack.lakhdatar.service.RazorpayService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Read-only investigation of historical, rejected staging refunds. Never qualifies a checkout. */
@RestController
@RequiredArgsConstructor
@Profile("staging")
@ConditionalOnProperty(name = "APP_ENV", havingValue = "staging")
public class StagingRefundReviewController {
    private final JdbcTemplate jdbc;
    private final AppProperties properties;
    private final RazorpayService gateway;

    public record Review(int failedRequests, int held, int linked, boolean signedCapture,
                         int refundEvents, boolean signedRefund, int providerRows,
                         boolean providerCaptured, long refundedMinor) {}

    @GetMapping("/api/v1/admin/qualification/razorpay/rejected/{run}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Review> review(@PathVariable String run) {
        var config = properties.razorpay();
        if (!run.matches("[1-9][0-9]{0,18}-[1-9][0-9]{0,5}")
                || config == null || config.keyId() == null || !config.keyId().startsWith("rzp_test_")
                || !"https://api.razorpay.com/v1".equals(config.baseUrl())) {
            return ResponseEntity.notFound().build();
        }
        // The IDs come only from one unambiguous disposable sale. Reject any mixed history.
        var matches = jdbc.query("""
                select p.provider_payment_id, p.provider_order_id,
                    count(*) as failures, count(*) filter (where r.manual_review_required) as held,
                    count(r.provider_refund_id) as linked,
                    exists(select 1 from payment_webhook_events w
                           where w.provider = 'RAZORPAY' and w.processed and w.event_type = 'payment.captured'
                             and w.payload #>> '{payload,payment,entity,order_id}' = p.provider_order_id
                             and w.payload #>> '{payload,payment,entity,id}' = p.provider_payment_id) as captured,
                    (select count(*) from payment_webhook_events w
                     where w.provider = 'RAZORPAY' and w.event_type like 'refund.%'
                       and w.payload #>> '{payload,refund,entity,payment_id}' = p.provider_payment_id) as events,
                    exists(select 1 from payment_webhook_events w
                           where w.provider = 'RAZORPAY' and w.processed and w.event_type = 'refund.processed'
                             and w.payload #>> '{payload,refund,entity,payment_id}' = p.provider_payment_id) as refunded
                from events e join orders o on o.event_id = e.id join payments p on p.order_id = o.id
                join refunds r on r.payment_id = p.id
                where current_database() = 'lakhdatar_staging' and e.slug = ? and e.name = ?
                  and p.provider = 'RAZORPAY' and p.currency = 'INR' and p.amount_minor = 10000
                  and (select count(*) from orders x join payments y on y.order_id=x.id
                       where x.event_id=e.id and y.provider_payment_id is not null) = 1
                  and (select count(*) from financial_ledger_entries l where l.payment_id=p.id
                       and l.entry_type='SALE' and l.amount_minor=10000) = 1
                  and not exists (select 1 from financial_ledger_entries l left join refunds f on l.refund_id=f.id
                                  where (l.payment_id=p.id or f.payment_id=p.id) and l.entry_type='REFUND')
                group by p.id, p.provider_payment_id, p.provider_order_id
                having count(*) between 2 and 100 and bool_and(r.status='FAILED' and r.amount_minor=10000)
                limit 2
                """, (rs, n) -> new Match(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                rs.getInt(5), rs.getBoolean(6), rs.getInt(7), rs.getBoolean(8)), "rzptest-" + run, "Enterprise E2E " + run);
        if (matches.size() != 1 || !matches.getFirst().valid()) return ResponseEntity.notFound().build();
        var local = matches.getFirst();
        var payment = gateway.fetchPayment(local.payment());
        if (!local.payment().equals(payment.id()) || !local.order().equals(payment.orderId())
                || payment.amount() != 10000 || !"INR".equals(payment.currency())
                || payment.amountRefunded() < 0 || payment.amountRefunded() > 10000) {
            return ResponseEntity.status(502).build();
        }
        var history = gateway.fetchRefundsForPayment(local.payment());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Review(
                local.failed(), local.held(), local.linked(), local.captured(), local.events(),
                local.refunded(), history.size(), payment.captured(), payment.amountRefunded()));
    }

    record Match(String payment, String order, int failed, int held, int linked,
                 boolean captured, int events, boolean refunded) {
        boolean valid() {
            return payment != null && payment.matches("pay_[A-Za-z0-9]+")
                    && order != null && order.matches("order_[A-Za-z0-9]+");
        }
    }
}
