package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.TicketType;
import com.neelastack.lakhdatar.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.util.*;
import java.util.stream.IntStream;

final class SeatPlan {
    private SeatPlan() {}

    static void configure(TicketType type, Integer width) {
        if (width == null) return;
        if (width < 1 || width > 36 || type.getTotalQuantity() > 26 * width
                || type.getMinPerOrder() > type.getTotalQuantity())
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LAYOUT",
                    "Use 1–36 seats per row, up to 26 rows, and a minimum within capacity.");
        type.setSeatsPerRow(width);
    }

    static List<String> labels(TicketType type) {
        int width = type.getSeatsPerRow();
        return IntStream.range(0, type.getTotalQuantity())
                .mapToObj(i -> String.valueOf((char) ('A' + i / width)) + (1 + i % width)).toList();
    }

    static String canonical(List<String> requested) {
        if (requested == null || requested.isEmpty()) return null;
        if (requested.stream().anyMatch(Objects::isNull)) throw invalid();
        return String.join(",", requested.stream().sorted().toList());
    }

    static String select(TicketType type, int quantity, List<String> requested, Set<String> occupied) {
        if (type.getSeatsPerRow() == null) {
            if (requested != null && !requested.isEmpty()) throw invalid();
            return null;
        }
        if (requested == null || requested.size() != quantity || new HashSet<>(requested).size() != quantity
                || !new HashSet<>(labels(type)).containsAll(requested)) throw invalid();
        if (!Collections.disjoint(occupied, requested))
            throw new ApiException(HttpStatus.CONFLICT, "SEAT_TAKEN", "A selected seat is no longer available. Choose seats again.");
        return canonical(requested);
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SEATS", "Choose one distinct available seat per ticket.");
    }
}
