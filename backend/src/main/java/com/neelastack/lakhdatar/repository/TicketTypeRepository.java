package com.neelastack.lakhdatar.repository;
import com.neelastack.lakhdatar.domain.Enums; import com.neelastack.lakhdatar.domain.TicketType; import jakarta.persistence.LockModeType; import org.springframework.data.jpa.repository.*; import org.springframework.data.repository.query.Param; import java.util.*;
public interface TicketTypeRepository extends JpaRepository<TicketType,Long>{
 Optional<TicketType> findByPublicId(UUID id);

 interface TicketTypeIdentity {
  Long getId();
  Long getEventId();
 }

 @Query("select t.id as id, t.eventId as eventId from TicketType t where t.publicId = :publicId")
 Optional<TicketTypeIdentity> findIdentityByPublicId(@Param("publicId") UUID publicId);
 List<TicketType> findByEventIdOrderByPriceMinorUnitsAsc(Long eventId);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select t from TicketType t where t.eventId=:eventId order by t.id asc") List<TicketType> findByEventIdForUpdateOrderByIdAsc(@Param("eventId") Long eventId);
 @Query("select t.eventId, coalesce(sum(t.soldQuantity),0) from TicketType t where t.eventId in :eventIds group by t.eventId") List<Object[]> soldByEventIds(@Param("eventIds") Collection<Long> eventIds);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select t from TicketType t where t.id=:id") Optional<TicketType> findByIdForUpdate(Long id);
 // Keep in sync with TicketType.priceAt. Both the price filters and cards use this expression.
 String PRICE_AT_NOW = "(case when t.earlyEndsAt > :now then t.earlyPriceMinor " +
         "when 100L*t.soldQuantity >= 1L*t.totalQuantity*t.capAt then t.capPrice " +
         "when 100L*t.soldQuantity >= 1L*t.totalQuantity*t.stepAt then t.stepPrice else t.priceMinorUnits end)";
 /** Per-event aggregate for catalogue cards: [eventId, minOnSalePrice, availableQuantity, totalQuantity, onSaleTypeCount, onSaleAvailableQuantity]. */
 @Query("select t.eventId, min(case when (t.saleStartsAt is null or t.saleStartsAt <= :now) and (t.saleEndsAt is null or t.saleEndsAt > :now) then " + PRICE_AT_NOW + " else null end), sum(t.totalQuantity - t.reservedQuantity - t.soldQuantity), sum(t.totalQuantity), sum(case when (t.saleStartsAt is null or t.saleStartsAt <= :now) and (t.saleEndsAt is null or t.saleEndsAt > :now) then 1 else 0 end), sum(case when (t.saleStartsAt is null or t.saleStartsAt <= :now) and (t.saleEndsAt is null or t.saleEndsAt > :now) then (t.totalQuantity - t.reservedQuantity - t.soldQuantity) else 0 end) from TicketType t where t.eventId in :eventIds and t.status = :status group by t.eventId")
 List<Object[]> aggregateForEvents(@org.springframework.data.repository.query.Param("eventIds") java.util.Collection<Long> eventIds, @org.springframework.data.repository.query.Param("status") Enums.TicketTypeStatus status, @org.springframework.data.repository.query.Param("now") java.time.Instant now);
}
