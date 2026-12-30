package com.neelastack.lakhdatar.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

final class PassTime {
    private PassTime() {}
    private static final DateTimeFormatter START = DateTimeFormatter.ofPattern("EEE, d MMM yyyy  /  h:mm a z", Locale.ENGLISH);

    static ZoneId zone(String id) {
        try { return ZoneId.of(id); }
        catch (java.time.DateTimeException | NullPointerException ignored) { return ZoneId.of("Asia/Kolkata"); }
    }

    static String format(Instant at, String id) {
        return at == null ? "Time to be announced" : START.withZone(zone(id)).format(at);
    }
}
