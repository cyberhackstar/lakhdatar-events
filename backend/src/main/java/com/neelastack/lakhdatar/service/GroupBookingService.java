package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.TicketType;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.EventRepository;
import com.neelastack.lakhdatar.repository.TicketTypeRepository;
import jakarta.validation.constraints.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GroupBookingService {
    private final JdbcTemplate db;
    private final EventRepository events;
    private final TicketTypeRepository types;
    private final RateLimitService limits;
    @Value("${app.worker.enabled:true}") private boolean workerEnabled;

    public record Share(@NotNull UUID invite,@Min(1) @Max(10) int spot) {}
    public record Plan(UUID invite,String slug,UUID ticketTypeId,Instant expiresAt,List<String> spots) {}
    private static ApiException unavailable() {
        return new ApiException(HttpStatus.CONFLICT,"GROUP_UNAVAILABLE","This group or spot is no longer available. Refresh the group link.");
    }

    @Transactional
    public Plan create(UUID eventId,UUID typeId,int count,String client) {
        if (!limits.allow("group-new:"+client,12,Duration.ofMinutes(10)))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"GROUP_LIMIT","Please try again later.");
        var event = events.findByPublicId(eventId).orElseThrow(GroupBookingService::unavailable);
        var type = types.findByPublicId(typeId).orElseThrow(GroupBookingService::unavailable);
        if (OrderService.bookingBlockCode(event,Instant.now())!=null || !event.getId().equals(type.getEventId())
                || count<2 || count>10 || count>type.getMaxPerOrder() || count>type.availableQuantity()
                || type.getSeatsPerRow()!=null || type.priceAt(Instant.now())<=0) throw unavailable();
        OrderService.validateTicketType(type,1);
        UUID invite=UUID.randomUUID();
        db.update("""
            insert into group_booking_spots(invite,spot,ticket_type_id)
            select ?,n,? from generate_series(1,?) n
            """,invite,type.getId(),count);
        return view(invite);
    }

    public Plan view(UUID invite) {
        var rows=db.query("""
            select e.slug,t.public_id,g.expires_at,o.status
            from group_booking_spots g join ticket_types t on t.id=g.ticket_type_id
            join events e on e.id=t.event_id left join orders o on o.id=g.order_id
            where g.invite=? and g.expires_at>now() and e.status='PUBLISHED'
            order by g.spot
            """,(r,i)->new Plan(invite,r.getString(1),r.getObject(2,UUID.class),r.getTimestamp(3).toInstant(),
                List.of(switch(String.valueOf(r.getString(4))) {
                    case "null","EXPIRED","CANCELLED" -> "OPEN";
                    case "CONFIRMED" -> "CONFIRMED";
                    default -> "PENDING";
                })),invite);
        if (rows.isEmpty()) throw unavailable();
        var first=rows.getFirst();
        return new Plan(invite,first.slug(),first.ticketTypeId(),first.expiresAt(),
                rows.stream().map(row->row.spots().getFirst()).toList());
    }

    // Called inside order creation after inventory and event locks. Losing a spot rolls back the entire hold.
    static void claim(JdbcTemplate db,Share share,long orderId,List<TicketType> types,int quantity) {
        if (quantity!=1 || types.size()!=1 || types.getFirst().getSeatsPerRow()!=null) throw unavailable();
        int claimed=db.update("""
            update group_booking_spots g set order_id=?
            where g.invite=? and g.spot=? and g.ticket_type_id=? and g.expires_at>clock_timestamp()
              and (g.order_id is null or exists (
                select 1 from orders o where o.id=g.order_id and o.status in ('EXPIRED','CANCELLED')))
            """,orderId,share.invite(),share.spot(),types.getFirst().getId());
        if (claimed!=1) throw unavailable();
    }

    static void checkRetry(JdbcTemplate db,Share share,long orderId) {
        var bound=db.query("select invite,spot from group_booking_spots where order_id=?",
                (r,i)->new Share(r.getObject(1,UUID.class),r.getInt(2)),orderId);
        if (!java.util.Objects.equals(share,bound.stream().findFirst().orElse(null))) throw unavailable();
    }

    @Scheduled(fixedDelay=3600000)
    public void cleanup() {
        if (workerEnabled) db.update("delete from group_booking_spots where expires_at<now()-interval '1 day'");
    }
}
