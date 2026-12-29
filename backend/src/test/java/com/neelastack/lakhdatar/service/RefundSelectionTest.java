package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.Payment;
import com.neelastack.lakhdatar.exception.ApiException;
import org.junit.jupiter.api.Test;
import java.util.List;

import static com.neelastack.lakhdatar.service.RefundService.selectCapturedProviderPayment;
import static org.junit.jupiter.api.Assertions.*;

class RefundSelectionTest {
    @Test void onlySelectVerifiedAttemptsFromTheOriginalOrder() {
        Payment payment = new Payment();
        payment.setAmountMinor(10000L);
        payment.setCurrency("INR");
        payment.setProviderOrderId("original");
        var foreign = attempt("other", "p1", true);
        var unconfirmed = attempt("original", "p2", false);
        var valid = attempt("original", "p3", true);
        var second = attempt("original", "p4", true);
        assertNull(selectCapturedProviderPayment(payment, List.of(foreign, unconfirmed)));
        assertSame(valid, selectCapturedProviderPayment(payment, List.of(foreign, unconfirmed, valid)));
        assertEquals("MULTIPLE_CAPTURED_PAYMENTS", assertThrows(ApiException.class,
                () -> selectCapturedProviderPayment(payment, List.of(valid, second))).code());
        payment.setProviderPaymentId("p3");
        assertNull(selectCapturedProviderPayment(payment, List.of(second)));
        assertSame(valid, selectCapturedProviderPayment(payment, List.of(second, valid)));
    }

    private PaymentGatewayProvider.ProviderPayment attempt(String order, String id, boolean captured) {
        return new PaymentGatewayProvider.ProviderPayment(id, order, 10000L, "INR", "captured",
                null, 0, null, captured);
    }
}
