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
public class ArtistFollowService {
    private final JdbcTemplate db;
    private final ArtistService artists;
    private final RateLimitService limits;
    private final TicketAlertMailer mail;
    @Value("${app.worker.enabled:true}") private boolean workerEnabled;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("artist-follow").factory());

    public void join(UUID artist,String address,String client) {
        if (!mail.enabled()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"ALERTS_OFF","Email alerts are unavailable.");
        String email = address.trim().toLowerCase(Locale.ROOT);
        if (!limits.allow("artist-client:"+client,15,Duration.ofMinutes(10)) ||
                !limits.allow("artist-mail:"+email,5,Duration.ofHours(1)))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"ALERT_LIMIT","Please try again later.");
        artists.profile(artist);
        db.update("""
            with created as (
                insert into artist_followers(artist_id,email,token) values(?,?,?)
                on conflict(artist_id,email) do update set created_at=now(),token=excluded.token
                where artist_followers.confirmed_at is null and artist_followers.created_at<=now()-interval '24 hours'
                returning id
            )
            insert into artist_messages(follower_id) select id from created
            on conflict(follower_id) where event_id is null
            do update set attempts=0,next_attempt=now(),sent_at=null
            """,artist,email,UUID.randomUUID());
    }

    public void manage(UUID token,boolean confirm) {
        if (!confirm) {
            db.update("delete from artist_followers where token=?",token);
            return;
        }
        if (db.update("""
            update artist_followers set confirmed_at=coalesce(confirmed_at,now())
            where token=? and (confirmed_at is not null or created_at>now()-interval '24 hours')
            """,token)==0)
            throw new ApiException(HttpStatus.GONE,"FOLLOW_EXPIRED","This link has expired. Follow the artist again.");
    }

    @Scheduled(fixedDelayString="${app.worker.artist-alert-ms:30000}")
    public void tick() {
        if (!workerEnabled || !running.compareAndSet(false,true)) return;
        executor.execute(() -> {
            try { processBatch(); }
            finally { running.set(false); }
        });
    }

    @PreDestroy public void stop() { executor.shutdown(); }

    record Delivery(long id,String email,UUID token,String artist,String organizer,String slug,String event) {}

    void processBatch() {
        db.update("delete from artist_followers where confirmed_at is null and created_at<=now()-interval '24 hours'");
        if (!mail.enabled()) return;
        for (int i=0;i<25;i++) {
            // Lease only one message per SMTP call. Recheck the public lineup on each attempt.
            var claimed = db.query("""
                with candidate as (
                    select m.id,f.email,f.token,a.name as artist,o.name as organizer,e.slug,e.name as show_name
                    from artist_messages m join artist_followers f on f.id=m.follower_id
                    join artists a on a.id=f.artist_id join organizers o on o.id=a.organizer_id
                    left join events e on e.id=m.event_id
                    left join event_artists l on l.artist_id=a.id and l.event_id=e.id
                    where m.next_attempt<=now() and m.attempts<5 and (
                        (m.event_id is null and f.confirmed_at is null and f.created_at>now()-interval '24 hours')
                        or (f.confirmed_at is not null and l.artist_id is not null and e.status='PUBLISHED'
                            and e.starts_at>now() and e.organizer_id=a.organizer_id))
                    order by m.next_attempt,m.id limit 1 for update of m skip locked
                )
                update artist_messages m set next_attempt=now()+interval '5 minutes',attempts=attempts+1
                from candidate c where m.id=c.id returning m.id,c.email,c.token,c.artist,c.organizer,c.slug,c.show_name
                """,(r,n)->new Delivery(r.getLong(1),r.getString(2),r.getObject(3,UUID.class),
                        r.getString(4),r.getString(5),r.getString(6),r.getString(7)));
            if (claimed.isEmpty()) return;
            var item = claimed.getFirst();
            try {
                mail.sendArtist(item);
                db.update("update artist_messages set sent_at=now(),next_attempt=null where id=?",item.id());
            } catch (org.springframework.mail.MailException retry) {
                // The lease sets the next retry. SMTP errors may include private addresses.
            }
        }
    }
}
