package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.Enums;
import com.neelastack.lakhdatar.domain.Event;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.EventRepository;
import com.neelastack.lakhdatar.security.UserPrincipal;
import jakarta.validation.constraints.*;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OfflineGateService {
    private final JdbcTemplate db;
    private final StaffAccessService access;
    private final EventRepository events;
    private final RateLimitService limits;
    private final QrCredentialService qr;
    private final CheckInService checkin;
    @Value("${app.checkin.early-window:30m}") private Duration early;

    public record Prepare(@NotNull UUID eventId,@NotBlank @Size(max=80) String gate,
                          @Min(1) @Max(16) int lane,@Min(1) @Max(16) int lanes,UUID previous) {}
    public record Snapshot(UUID lease,int lane,int lanes,Instant issuedAt,Instant expiresAt,List<String> roster) {}
    public record Entry(@NotNull UUID lease,@NotNull UUID scanId,@NotNull UUID ticketId,
                        @NotNull @Pattern(regexp="[A-Za-z0-9_-]{43}") String proof,
                        @Min(0) @Max(300000) long elapsedMs) {}
    public record Result(String result) {}
    public record Gate(String gate,long accepted) {}
    public record Attendance(UUID staff,long total,long admitted,long conflicts,List<Gate> gates) {}
    private record Lease(UUID id,long event,long staff,String gate,int lane,int lanes,Instant issued,Instant expires) {}

    private static ApiException denied() {
        return new ApiException(HttpStatus.FORBIDDEN,"GATE_DENIED","This scanner is not assigned to the event and gate.");
    }

    private Event authorized(UUID id,String gate,UserPrincipal user) {
        Event e=events.findByPublicId(id).orElseThrow(OfflineGateService::denied);
        if (!access.canAccessEventAndGate(e,user.userId(),user.role(),gate)) throw denied();
        return e;
    }

    private void limit(String action,int count,UserPrincipal user) {
        if (!limits.allowFailOpen(action+":"+user.userId(),count,Duration.ofMinutes(1)))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"RATE_LIMITED","Please wait before retrying.");
    }

    @Transactional(readOnly=true)
    public Attendance attendance(UUID eventId,String gate,UserPrincipal user) {
        limit("gate-counts",30,user);
        var e=authorized(eventId,gate,user);
        var gates=db.query("""
            select gate,count(*) from ticket_checkins where event_id=? and result='ACCEPTED'
            group by gate order by count(*) desc,gate
            """,(r,n)->new Gate(r.getString(1),r.getLong(2)),e.getId());
        long total=db.queryForObject("select count(*) from tickets where event_id=? and status in ('ISSUED','CHECKED_IN')",Long.class,e.getId());
        long conflicts=db.queryForObject("""
            select count(*) from offline_gate_receipts r join offline_gate_leases l on l.id=r.lease_id
            where l.event_id=? and r.result<>'ACCEPTED'
            """,Long.class,e.getId());
        UUID actor=db.queryForObject("select public_id from users where id=?",UUID.class,user.userId());
        return new Attendance(actor,total,gates.stream().mapToLong(Gate::accepted).sum(),conflicts,gates);
    }

    @Transactional
    public Snapshot prepare(Prepare request,UserPrincipal user) {
        limit("gate-prepare",8,user);
        var e=authorized(request.eventId(),request.gate(),user);
        // Serialize lane allocation per event, including concurrent first requests.
        db.queryForObject("select id from events where id=? for update",Long.class,e.getId());
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        if (request.lane()>request.lanes() || e.getStatus()!=Enums.EventStatus.PUBLISHED
                || now.isBefore(e.getStartsAt().minus(early)) || (e.getEndsAt()!=null && !now.isBefore(e.getEndsAt()))
                || !Boolean.TRUE.equals(db.queryForObject("select status='PUBLISHED' from events where id=?",Boolean.class,e.getId())))
            throw new ApiException(HttpStatus.CONFLICT,"GATE_CLOSED","Check the lane numbers and event entry window.");
        var active=db.query("""
            select id,staff_id,gate,lane,lanes from offline_gate_leases
            where event_id=? and expires_at>clock_timestamp()
            """,(r,n)->new Lease(r.getObject(1,UUID.class),e.getId(),r.getLong(2),r.getString(3),
                    r.getInt(4),r.getInt(5),null,null),e.getId());
        for (var l:active) {
            if (l.lanes()!=request.lanes() || (l.lane()==request.lane() && !(l.id().equals(request.previous())
                    && l.staff()==user.userId() && l.gate().equals(request.gate()))))
                throw new ApiException(HttpStatus.CONFLICT,"LANE_BUSY","Use the same lane count and a different free lane, or wait for expiry.");
        }
        UUID lease=UUID.randomUUID();
        Instant end=now.plusSeconds(300);
        if (e.getEndsAt()!=null && end.isAfter(e.getEndsAt())) end=e.getEndsAt();
        if (request.previous()!=null)
            db.update("""
                update offline_gate_leases set expires_at=? where id=? and event_id=? and staff_id=?
                and gate=? and lane=? and expires_at>? and issued_at<?
                """,utc(now),request.previous(),e.getId(),user.userId(),request.gate(),request.lane(),utc(now),utc(now));
        db.update("""
            insert into offline_gate_leases(id,event_id,staff_id,gate,lane,lanes,issued_at,expires_at)
            values(?,?,?,?,?,?,?,?)
            """,lease,e.getId(),user.userId(),request.gate(),request.lane(),request.lanes(),utc(now),utc(end));
        var roster=db.query("""
            select qr_credential_hash from tickets where event_id=? and status='ISSUED'
            and mod(get_byte(uuid_send(public_id),0),?)=? limit 50001
            """,(r,n)->qr.hash(qr.hash(lease+":"+r.getString(1))),e.getId(),request.lanes(),request.lane()-1);
        if (roster.size()>50000)
            throw new ApiException(HttpStatus.CONFLICT,"LANE_SIZE","Choose more lanes for this event.");
        return new Snapshot(lease,request.lane(),request.lanes(),now,end,roster);
    }

    private static OffsetDateTime utc(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }

    @Transactional
    public Result sync(Entry item,UserPrincipal user) {
        limit("gate-sync",300,user);
        var l=db.query("""
            select event_id,staff_id,gate,lane,lanes,issued_at,expires_at from offline_gate_leases
            where id=? and staff_id=? for update
            """,(r,n)->new Lease(item.lease(),r.getLong(1),r.getLong(2),r.getString(3),r.getInt(4),
                    r.getInt(5),r.getTimestamp(6).toInstant(),r.getTimestamp(7).toInstant()),
                    item.lease(),user.userId()).stream().findFirst().orElseThrow(OfflineGateService::denied);
        var event=events.findById(l.event()).orElseThrow(OfflineGateService::denied);
        if (!access.canAccessEventAndGate(event,user.userId(),user.role(),l.gate())) throw denied();
        var previous=db.query("select ticket_public_id,result from offline_gate_receipts where lease_id=? and scan_id=?",
                (r,n)->new Result(item.ticketId().equals(r.getObject(1,UUID.class))?r.getString(2):"INVALID"),
                l.id(),item.scanId());
        if (!previous.isEmpty()) return previous.getFirst();
        var at=l.issued().plusMillis(item.elapsedMs());
        var credential=qr.offlineCredential(item.ticketId(),l.id(),item.proof());
        String result="INVALID";
        if (at.isBefore(l.expires()) && !at.isAfter(Instant.now()) && credential!=null
                && (item.ticketId().getMostSignificantBits()>>>56)%l.lanes()==l.lane()-1) {
            // The server still checks the current credential, assignment, event and locked ticket.
            result=checkin.scan(new CheckInService.ScanRequest(credential,event.getPublicId(),user.userId(),
                    user.role(),l.gate(),item.scanId().toString())).result().name();
        }
        db.update("""
            insert into offline_gate_receipts(lease_id,scan_id,ticket_public_id,scanned_at,result)
            values(?,?,?,?,?)
            """,l.id(),item.scanId(),item.ticketId(),utc(at),result);
        return new Result(result);
    }
}
