package com.neelastack.lakhdatar.repository;
import com.neelastack.lakhdatar.domain.Ticket; import jakarta.persistence.LockModeType; import org.springframework.data.jpa.repository.*; import org.springframework.data.repository.query.Param; import java.util.*;
public interface TicketRepository extends JpaRepository<Ticket,Long>{
 interface OrderPosition {
     int getOrdinal();
     long getTotal();
     String getSection();
     String getIssuer();
 }
 @Query(value = """
     select count(*) filter (where t.ticket_number <= :number) as ordinal, count(*) as total,
            max(tt.name) as section, max(u.full_name) as issuer
     from tickets t
     left join ticket_types tt on t.ticket_number = :number and tt.id = t.ticket_type_id
     left join users u on t.ticket_number = :number and u.id = t.issued_by_user_id
     where t.order_id = :orderId
     """, nativeQuery = true)
 OrderPosition orderPosition(@Param("orderId") Long orderId, @Param("number") String number);

 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select t from Ticket t where t.orderId=:orderId order by t.id")
 List<Ticket> lockForRefund(@Param("orderId") Long orderId);
 @Query("select tt.id, tt.name from TicketType tt where tt.id in :ids")
 List<Object[]> sectionNames(@Param("ids") Set<Long> ids);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select t from Ticket t where t.publicId=:id") Optional<Ticket> findByPublicIdForUpdate(UUID id);
 Optional<Ticket> findByPublicId(UUID id); Optional<Ticket> findByTicketNumber(String number); List<Ticket> findByOrderIdOrderByTicketNumberAsc(Long orderId); List<Ticket> findByEventIdOrderByTicketNumberAsc(Long eventId);
 long countByEventId(Long eventId); long countByEventIdAndStatus(Long eventId, com.neelastack.lakhdatar.domain.Enums.TicketStatus status);
 @org.springframework.data.jpa.repository.Modifying(clearAutomatically=true, flushAutomatically=true)
 @org.springframework.data.jpa.repository.Query(value="update tickets set status='CANCELLED' where event_id=:eventId and status='ISSUED'", nativeQuery=true)
 int cancelIssuedForEvent(@Param("eventId") Long eventId);
 @org.springframework.data.jpa.repository.Modifying(clearAutomatically=true, flushAutomatically=true)
 @org.springframework.data.jpa.repository.Query(value="update tickets set status='CANCELLED' where order_id=:orderId and status<>'CHECKED_IN'", nativeQuery=true)
 int cancelNonCheckedInForOrder(@Param("orderId") Long orderId);
 @org.springframework.data.jpa.repository.Modifying(clearAutomatically=false, flushAutomatically=true)
 @org.springframework.data.jpa.repository.Query(value="""
      update tickets t
         set status='CHECKED_IN', checked_in_at=:checkedInAt
       where t.id=:ticketId
         and t.event_id=:eventId
         and t.status='ISSUED'
         and exists (select 1 from events e where e.id=t.event_id and e.status='PUBLISHED')
      """, nativeQuery=true)
 int markCheckedInIfEventPublished(@Param("ticketId") Long ticketId, @Param("eventId") Long eventId, @Param("checkedInAt") java.time.Instant checkedInAt);
 @Query("select t.eventId, count(t) from Ticket t where t.eventId in :eventIds and t.status=:status group by t.eventId") List<Object[]> countByEventIdsAndStatus(@Param("eventIds") Collection<Long> eventIds, @Param("status") com.neelastack.lakhdatar.domain.Enums.TicketStatus status);
}
