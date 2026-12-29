package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.Enums;
import com.neelastack.lakhdatar.domain.TicketType;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.EventRepository;
import com.neelastack.lakhdatar.repository.TicketTypeRepository;
import com.neelastack.lakhdatar.security.UserPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DemandPricingService {
    private final JdbcTemplate db;
    private final TicketTypeRepository types;
    private final EventRepository events;
    private final EventAccessService access;
    private final AuditService audit;

    public record Rule(int stepAt,long stepPrice,int capAt,long capPrice) {}
    public record Change(long expectedBase,@Valid Rule previous,@NotNull Boolean enabled,@Valid Rule rule) {}
    public record History(Instant changedAt,String reason,int sold,int capacity,long priceMinor,long baseMinor,Rule rule) {}
    public record Sales(long unitMinor,long quantity,long revenueMinor) {}
    public record Dashboard(long baseMinor,long currentMinor,int sold,int capacity,Rule rule,
                            List<History> history,List<Sales> sales) {}

    private static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND,"SECTION_NOT_FOUND","Ticket section not found.");
    }

    private TicketType section(UUID eventId,UUID sectionId,UserPrincipal actor,boolean write) {
        if (actor==null || !("ADMIN".equals(actor.role()) || "ORGANIZER".equals(actor.role())))
            throw new ApiException(HttpStatus.FORBIDDEN,"FORBIDDEN","Only organizers can manage pricing.");
        var identity=types.findIdentityByPublicId(sectionId).orElseThrow(DemandPricingService::missing);
        // Match the inventory lock order used in checkout. The projection does not cache a stale entity.
        var type=(write ? types.findByIdForUpdate(identity.getId()) : types.findById(identity.getId()))
                .orElseThrow(DemandPricingService::missing);
        var event=(write ? events.findByIdForUpdate(type.getEventId()) : events.findById(type.getEventId()))
                .orElseThrow(DemandPricingService::missing);
        if (!event.getPublicId().equals(eventId) || !access.canManageEvent(actor,event.getId())) throw missing();
        if (write && !List.of(Enums.EventStatus.DRAFT,Enums.EventStatus.PUBLISHED,Enums.EventStatus.UNPUBLISHED).contains(event.getStatus()))
            throw new ApiException(HttpStatus.CONFLICT,"EVENT_CLOSED","This event is closed for changes.");
        return type;
    }

    private static Rule rule(TicketType t) {
        return t.getStepAt()==null ? null : new Rule(t.getStepAt(),t.getStepPrice(),t.getCapAt(),t.getCapPrice());
    }

    @Transactional(readOnly=true)
    public Dashboard read(UUID eventId,UUID sectionId,UserPrincipal actor) {
        var t=section(eventId,sectionId,actor,false);
        var history=db.query("""
            select changed_at,reason,sold,capacity,price_minor,base_minor,step_at,step_price,cap_at,cap_price
            from demand_price_history where ticket_type_id=? order by id desc limit 30
            """,(r,n)->new History(r.getTimestamp(1).toInstant(),r.getString(2),r.getInt(3),r.getInt(4),
                r.getLong(5),r.getLong(6),r.getObject(7)==null?null:new Rule(r.getInt(7),r.getLong(8),r.getInt(9),r.getLong(10))),t.getId());
        var sales=db.query("""
            select i.unit_price_minor,sum(i.quantity),sum(i.subtotal_minor)
            from order_items i join orders o on o.id=i.order_id
            where i.ticket_type_id=? and o.status='CONFIRMED' and i.unit_price_minor>0
            group by i.unit_price_minor order by i.unit_price_minor
            """,(r,n)->new Sales(r.getLong(1),r.getLong(2),r.getLong(3)),t.getId());
        return new Dashboard(t.getPriceMinorUnits(),t.priceAt(Instant.now()),t.getSoldQuantity(),
                t.getTotalQuantity(),rule(t),history,sales);
    }

    @Transactional
    public void save(UUID eventId,UUID sectionId,Change input,UserPrincipal actor) {
        var t=section(eventId,sectionId,actor,true);
        if (input.expectedBase()!=t.getPriceMinorUnits() || !Objects.equals(input.previous(),rule(t)))
            throw new ApiException(HttpStatus.CONFLICT,"STALE_RULE","Pricing changed. Refresh before editing.");
        Rule r=input.rule();
        if (input.enabled()!=(r!=null) || (r!=null && (r.stepAt()<1 || r.capAt()<=r.stepAt() || r.capAt()>99
                || r.stepPrice()<=t.getPriceMinorUnits() || r.capPrice()<=r.stepPrice() || r.capPrice()>1000000000L)))
            throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_RULE","Use increasing thresholds from 1 to 99% and increasing prices above regular, up to ₹1 crore.");
        t.setStepAt(r==null?null:r.stepAt());
        t.setStepPrice(r==null?null:r.stepPrice());
        t.setCapAt(r==null?null:r.capAt());
        t.setCapPrice(r==null?null:r.capPrice());
        types.saveAndFlush(t);
        audit.log(actor.userId(),r==null?"DEMAND_PRICING_DISABLED":"DEMAND_PRICING_SAVED","EVENT",eventId.toString(),sectionId.toString());
    }
}
