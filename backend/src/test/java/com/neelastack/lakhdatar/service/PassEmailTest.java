package com.neelastack.lakhdatar.service;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PassEmailTest {
    @Test void escapeEventAndLinkWithoutLosingPrivateFragments() {
        String html = PassEmail.open("Update", "A&B <img>", "5% off")
                + PassEmail.button("https://example.org/transfer#guest=demo\" onclick=\"x", "View <pass>")
                + PassEmail.close();
        assertTrue(html.contains("width=\"100%\""));
        assertTrue(html.contains("A&amp;B &lt;img&gt;"));
        assertTrue(html.contains("#guest=demo&quot;"));
        assertFalse(html.contains("onclick=\""));
        assertFalse(html.contains("<pass>"));
    }

    @Test void eventDateFollowsVenueEvenAcrossMidnight() {
        var instant = Instant.parse("2027-02-13T19:30:00Z");
        assertTrue(PassTime.format(instant, "America/New_York").contains("13 Feb 2027"));
        assertTrue(PassTime.format(instant, "Asia/Kolkata").contains("14 Feb 2027"));
        assertEquals(PassTime.format(instant, "Asia/Kolkata"), PassTime.format(instant, "invalid"));
    }
}
