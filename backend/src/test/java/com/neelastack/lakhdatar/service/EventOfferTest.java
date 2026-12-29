package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.exception.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EventOfferTest {
    @Test void earlyPriceEndsAtExactCutoff() {
        var type = new com.neelastack.lakhdatar.domain.TicketType();
        type.setPriceMinorUnits(12000L);
        assertEquals(12000L,type.priceAt(Instant.EPOCH));
        type.setEarlyPriceMinor(8900L);
        type.setEarlyEndsAt(Instant.EPOCH);
        assertEquals(8900L,type.priceAt(Instant.EPOCH.minusNanos(1)));
        assertEquals(12000L,type.priceAt(Instant.EPOCH));
    }

    @Test void unitRoundingPreservesPaiseAndLargeAmounts() {
        assertEquals(8003, EventOffer.unit(10003,20));
        assertEquals(Long.MAX_VALUE, EventOffer.unit(Long.MAX_VALUE,0));
        assertEquals(922337203685477581L, EventOffer.unit(Long.MAX_VALUE,90));
    }

    @Test void rejectsExpiredOrUnknownCodes() {
        var expired = new EventOffer("MUSIC",15,0,Instant.EPOCH);
        assertEquals("OFFER_INVALID", assertThrows(ApiException.class,
                () -> EventOffer.quote(expired,"MUSIC",List.of(),Map.of())).code());
        assertThrows(ApiException.class, () -> EventOffer.quote(null,"OTHER",List.of(),Map.of()));
    }
}
