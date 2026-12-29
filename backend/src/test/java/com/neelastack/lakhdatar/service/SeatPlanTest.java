package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.TicketType;
import com.neelastack.lakhdatar.exception.ApiException;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SeatPlanTest {
    private TicketType section(int total, Integer width) {
        var t = new TicketType();
        t.setTotalQuantity(total);
        SeatPlan.configure(t, width);
        return t;
    }

    @Test void partialRowsAndBounds() {
        assertEquals(List.of("A1","A2","B1"), SeatPlan.labels(section(3,2)));
        assertEquals("Z36", SeatPlan.labels(section(936,36)).getLast());
        assertThrows(ApiException.class, () -> section(937,36));
        assertThrows(ApiException.class, () -> section(1,0));
    }

    @Test void rejectsMissingRepeatedOccupiedAndNonexistentSeats() {
        var tier = section(5,3);
        assertEquals("A2,B1", SeatPlan.select(tier,2,List.of("B1","A2"),Set.of("A1")));
        assertThrows(ApiException.class, () -> SeatPlan.select(tier,1,null,Set.of()));
        assertThrows(ApiException.class, () -> SeatPlan.select(tier,2,List.of("A1","A1"),Set.of()));
        assertThrows(ApiException.class, () -> SeatPlan.select(tier,1,List.of("B3"),Set.of()));
        assertEquals("SEAT_TAKEN", assertThrows(ApiException.class,
                () -> SeatPlan.select(tier,1,List.of("A1"),Set.of("A1"))).code());
    }

    @Test void generalAdmissionNeedsNoLabels() {
        var tier = section(2000,null);
        assertNull(SeatPlan.select(tier,3,null,Set.of()));
        assertThrows(ApiException.class, () -> SeatPlan.select(tier,1,List.of("A1"),Set.of()));
    }
}
