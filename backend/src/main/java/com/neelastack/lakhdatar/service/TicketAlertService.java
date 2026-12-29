package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.exception.ApiException;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TicketAlertService {
    private final JdbcTemplate db;
    private final RateLimitService limits;
    private final TicketAlertMailer mail;
    @Value("${app.worker.enabled:true}") private boolean workerEnabled;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("ticket-alert").factory());

    private static final String OPEN = """
        e.status='PUBLISHED' and t.status='ACTIVE'
        and coalesce(e.ends_at,e.starts_at)>now()
        and (e.booking_starts_at is null or e.booking_starts_at<=now())
        and (e.booking_ends_at is null or e.booking_ends_at>now())
        and (t.sale_starts_at is null or t.sale_starts_at<=now())
        and (t.sale_ends_at is null or t.sale_ends_at>now())
        """;
    private static final String AVAILABLE = "t.total_quantity-t.sold_quantity-t.reserved_quantity >= t.min_per_order";

    public void join(UUID type, String address, String client) {
        if (!mail.enabled()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"ALERTS_OFF","Email alerts are unavailable.");
        String email = address.trim().toLowerCase(Locale.ROOT);
        if (!limits.allow("alert-client:"+client,15,Duration.ofMinutes(10)) ||
                !limits.allow("alert-mail:"+email,5,Duration.ofHours(1)))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"ALERT_LIMIT","Please try again later.");
        // An existing subscription has the same public response as a new one.
        Boolean eligible = db.queryForObject("""
            select exists(select 1 from ticket_types t join events e on e.id=t.event_id
              where t.public_id=? and
            """ + OPEN + " and not (" + AVAILABLE + "))",Boolean.class,type);
        if (!Boolean.TRUE.equals(eligible))
            throw new ApiException(HttpStatus.CONFLICT,"ALERT_UNAVAILABLE","Refresh the event to see current ticket availability.");
        db.update("""
            insert into ticket_alerts(token,ticket_type_id,email)
            select ?,id,? from ticket_types where public_id=?
            on conflict(ticket_type_id,email) do nothing
            """,UUID.randomUUID(),email,type);
    }

    public void manage(UUID token, boolean confirm) {
        if (!confirm) {
            db.update("delete from ticket_alerts where token=?",token);
            return;
        }
        int changed = db.update("""
            update ticket_alerts set confirmed=true, attempts=0, next_attempt=now()
            where token=? and not confirmed and created_at>now()-interval '24 hours'
            """,token);
        if (changed==0 && !Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from ticket_alerts where token=? and confirmed)",Boolean.class,token)))
            throw new ApiException(HttpStatus.GONE,"ALERT_EXPIRED","This link has expired or the alert has ended.");
    }

    @Scheduled(fixedDelayString="${app.worker.ticket-alert-ms:15000}")
    public void tick() {
        if (!workerEnabled || !running.compareAndSet(false,true)) return;
        executor.execute(() -> {
            try { processBatch(); }
            finally { running.set(false); }
        });
    }

    @PreDestroy public void stop() { executor.shutdown(); }

    record Delivery(UUID token, String email, boolean confirmed, String slug, String event, String section) {}

    void processBatch() {
        db.update("""
            delete from ticket_alerts a using ticket_types t, events e
            where a.ticket_type_id=t.id and t.event_id=e.id and (
              (not a.confirmed and a.created_at<=now()-interval '24 hours')
              or e.status in ('CANCELLED','COMPLETED','ARCHIVED')
              or coalesce(e.ends_at,e.starts_at)<=now() or e.booking_ends_at<=now() or t.sale_ends_at<=now())
            """);
        if (!mail.enabled()) return;
        for (int i=0;i<25;i++) {
            // Claim one message at a time. Never hold a database transaction during SMTP.
            var claimed = db.query("""
                with candidate as (
                  select a.token,e.slug,e.name as event_name,t.name as section
                  from ticket_alerts a join ticket_types t on t.id=a.ticket_type_id join events e on e.id=t.event_id
                  where a.next_attempt<=now() and a.attempts<5 and
                """ + OPEN + " and (not a.confirmed or " + AVAILABLE + ") " + """
                  order by a.next_attempt,a.created_at limit 1 for update of a skip locked
                )
                update ticket_alerts a set next_attempt=now()+interval '5 minutes', attempts=attempts+1
                from candidate c where a.token=c.token
                returning a.token,a.email,a.confirmed,c.slug,c.event_name,c.section
                """,(rs,n) -> new Delivery(rs.getObject(1,UUID.class),rs.getString(2),rs.getBoolean(3),
                        rs.getString(4),rs.getString(5),rs.getString(6)));
            if (claimed.isEmpty()) break;
            Delivery item = claimed.getFirst();
            try { mail.send(item); }
            catch (org.springframework.mail.MailException failure) {
                // Keep the lease for a bounded retry. SMTP exceptions can contain personal data.
                continue;
            }
            if (item.confirmed()) db.update("delete from ticket_alerts where token=?",item.token());
            else db.update("update ticket_alerts set next_attempt=null where token=? and not confirmed",item.token());
        }
        db.update("delete from ticket_alerts where attempts>=5 and next_attempt<=now()");
    }
}
