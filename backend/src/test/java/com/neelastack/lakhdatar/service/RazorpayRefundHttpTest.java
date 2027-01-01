package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.config.AppProperties;
import com.neelastack.lakhdatar.exception.ApiException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RazorpayRefundHttpTest {
    private static final String REFUND = """
            {"id":"rfnd_1","payment_id":"pay_1","amount":500,"status":"processed","receipt":"ref-1"}
            """;
    private HttpServer server;
    private RazorpayService service;
    private final AtomicReference<String> request = new AtomicReference<>();
    private volatile String response = REFUND;
    private volatile int httpStatus = 200;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                        + " " + exchange.getRequestHeaders().getFirst("X-Refund-Idempotency"));
                exchange.getRequestBody().readAllBytes();
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(httpStatus, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var props = mock(AppProperties.class);
        when(props.razorpay()).thenReturn(new AppProperties.Razorpay("test", "test", "test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", 120000, 30000, 3000, 8000));
        service = new RazorpayService(props);
    }

    @AfterEach void stop() { server.stop(0); }

    private RazorpayService.RefundRef submit() {
        return service.refund("pay_1", 500, "test", "ref-1", "retry-key-123");
    }

    @Test void retryUsesSameKeyAndChecksResponse() {
        for (int i = 0; i < 2; i++) {
            assertEquals(new RazorpayService.RefundRef("rfnd_1", "processed", 500), submit());
            assertEquals("POST /v1/payments/pay_1/refund retry-key-123", request.get());
        }
    }

    @Test void rejectionUsesFixedCategoriesWithoutLeakingTheResponse() {
        httpStatus = 400;
        for (String[] example : new String[][] {
                {"not enough balance", "RZP_LOW_BALANCE"},
                {"Refunds cannot be created on your account", "RZP_DISABLED"},
                {"Duplicate receipt found for this refund request.", "RZP_DUPLICATE_RECEIPT"},
                {"Refund is currently not supported for this payment method.", "RZP_UNSUPPORTED"},
                {"Invalid input", "RZP_INVALID_INPUT"},
                {"unknown", "RZP_REJECTED"}}) {
            response = """
                    {"error":{"description":"%s private-reference","metadata":{"key":"private-value"}}}
                    """.formatted(example[0]);
            var failure = assertThrows(RazorpayService.RefundRejected.class, this::submit);
            assertEquals(example[1], failure.code());
            assertFalse(failure.getMessage().contains("private"));
            assertNull(failure.getCause());
        }
        response = "private-non-json";
        assertEquals("RZP_REJECTED", assertThrows(RazorpayService.RefundRejected.class, this::submit).code());
        for (var code : RazorpayService.Rejection.values()) assertTrue(code.name().length() <= 32);
    }

    @Test void reportsOnlyKnownValidationFieldsAndPreservesHolds() {
        httpStatus = 400;
        for (String[] mapping : new String[][] {
                {"payment_id", "RZP_INVALID_PAYMENT"}, {"speed", "RZP_INVALID_SPEED"},
                {"receipt", "RZP_INVALID_RECEIPT"}, {"notes.private", "RZP_INVALID_NOTES"},
                {"amount", "RZP_INVALID_AMOUNT"}, {"private", "RZP_INVALID_INPUT"}}) {
            response = """
                    {"error":{"field":"%s","description":"Invalid input private-reference","metadata":{"secret":"private"}}}
                    """.formatted(mapping[0]);
            var failure = assertThrows(RazorpayService.RefundRejected.class, this::submit);
            assertEquals(mapping[1], failure.code());
            assertFalse(failure.getMessage().contains("private"));
        }
        response = """
                {"error":{"field":"receipt","description":"Duplicate receipt found"}}
                """;
        assertEquals("RZP_DUPLICATE_RECEIPT", assertThrows(RazorpayService.RefundRejected.class, this::submit).code());
        response = """
                {"error":{"field":"notes","description":"Operation is in progress"}}
                """;
        assertEquals("PAYMENT_PROVIDER_UNAVAILABLE", assertThrows(ApiException.class, this::submit).code());
    }

    @Test void retryableFailuresKeepTheOriginalOperationAndDoNotReclassifyOtherEndpoints() {
        response = """
                {"error":{"description":"Another payment operation is in progress."}}
                """;
        for (int status : new int[]{400, 409, 429, 503}) {
            httpStatus = status;
            assertEquals("PAYMENT_PROVIDER_UNAVAILABLE", assertThrows(ApiException.class, this::submit).code());
            assertEquals("POST /v1/payments/pay_1/refund retry-key-123", request.get());
        }
        httpStatus = 409;
        response = """
                {"error":{"description":"Different request with the same idempotency key."}}
                """;
        assertEquals("RZP_KEY_CONFLICT", assertThrows(RazorpayService.RefundRejected.class, this::submit).code());
        httpStatus = 400;
        assertEquals("PAYMENT_PROVIDER_UNAVAILABLE", assertThrows(ApiException.class,
                () -> service.fetchRefundsForPayment("pay_1")).code());
    }

    @Test void rejectsUnrelatedOrMalformedConfirmation() {
        for (String bad : new String[]{REFUND.replace("pay_1", "pay_2"), REFUND.replace("ref-1", "ref-2"),
                REFUND.replace("500", "501"), REFUND.replace("rfnd_1", ""), REFUND.replace("processed", "")}) {
            response = bad;
            assertThrows(ApiException.class, this::submit);
        }
        response = REFUND;
        assertThrows(ApiException.class, () -> service.fetchRefund("pay_1", "rfnd_2"));
    }

    @Test void rejectsIncompleteHistoryAndAllowsManualRefunds() {
        for (String bad : new String[]{"{}", "{\"items\":[{}]}", "{\"items\":[" + REFUND.replace("pay_1","pay_2") + "]}"}) {
            response = bad;
            assertThrows(ApiException.class, () -> service.fetchRefundsForPayment("pay_1"));
        }
        response = "{\"items\":[" + REFUND.replace("\"ref-1\"", "null") + "]}";
        assertNull(service.fetchRefundsForPayment("pay_1").getFirst().receipt());
        response = "{\"items\":[]}";
        assertTrue(service.fetchRefundsForPayment("pay_1").isEmpty());
    }
}
