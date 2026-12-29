package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.TicketType;
import com.neelastack.lakhdatar.exception.ApiException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

public record EventOffer(String code, int percentOff, long minimumMinor, Instant expiresAt) {
    public record Quote(String code, int percentOff, long subtotalMinor, long discountMinor, long payableMinor) {}
    public record Summary(long confirmedOrders, long bookedMinor, long savedMinor) {}

    static String normalize(String code) {
        return code == null ? null : code.trim().toUpperCase(Locale.ROOT);
    }

    static EventOffer read(JdbcTemplate db, long eventId) {
        return db.query("select code,percent_off,minimum_minor,expires_at from event_offers where event_id=?",
                (rs,n) -> new EventOffer(rs.getString(1), rs.getInt(2), rs.getLong(3),
                        rs.getTimestamp(4).toInstant()), eventId).stream().findFirst().orElse(null);
    }

    static Summary summary(JdbcTemplate db, long eventId) {
        return db.queryForObject("""
                select count(*), coalesce(sum(total_minor_units),0), coalesce(sum(discount_minor),0)
                from orders where event_id=? and offer_code is not null and status='CONFIRMED'
                """, (rs,n) -> new Summary(rs.getLong(1),rs.getLong(2),rs.getLong(3)), eventId);
    }

    void save(JdbcTemplate db, long eventId) {
        String key = normalize(code);
        if (key == null || !key.matches("[A-Z0-9_-]{4,32}") || percentOff < 1 || percentOff > 90 ||
                minimumMinor < 0 || expiresAt == null || !expiresAt.isAfter(Instant.now()))
            throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_OFFER","Check code, percentage, minimum and expiry.");
        db.update("""
                insert into event_offers(event_id,code,percent_off,minimum_minor,expires_at) values (?,?,?,?,?)
                on conflict(event_id) do update set code=excluded.code,percent_off=excluded.percent_off,
                  minimum_minor=excluded.minimum_minor,expires_at=excluded.expires_at
                """, eventId, key, percentOff, minimumMinor, Timestamp.from(expiresAt));
    }

    // Round each ticket's saving down to whole paise so issued prices sum to the captured amount.
    static long unit(long price, int percent) {
        return price - (price / 100 * percent + price % 100 * percent / 100);
    }

    static Quote quote(EventOffer offer, String requested, List<TicketType> types, Map<UUID,Integer> counts) {
        return quote(offer,requested,types,counts,Instant.now());
    }

    static Quote quote(EventOffer offer, String requested, List<TicketType> types, Map<UUID,Integer> counts, Instant now) {
        if (offer == null || !offer.code.equals(normalize(requested)) || !offer.expiresAt.isAfter(now))
            throw new ApiException(HttpStatus.CONFLICT,"OFFER_INVALID","This code is invalid or expired for this event.");
        long subtotal = 0, payable = 0;
        for (TicketType t : types) {
            int qty = counts.get(t.getPublicId());
            subtotal = Math.addExact(subtotal, Math.multiplyExact(t.priceAt(now),qty));
            payable = Math.addExact(payable, Math.multiplyExact(unit(t.priceAt(now),offer.percentOff),qty));
        }
        if (subtotal < offer.minimumMinor || payable < 100 || subtotal == payable)
            throw new ApiException(HttpStatus.CONFLICT,"OFFER_INELIGIBLE","This cart does not qualify for the offer.");
        return new Quote(offer.code, offer.percentOff, subtotal, subtotal - payable, payable);
    }
}
