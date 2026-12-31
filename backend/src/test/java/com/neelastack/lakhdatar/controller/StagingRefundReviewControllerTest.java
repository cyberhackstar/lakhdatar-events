package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.config.AppProperties;
import com.neelastack.lakhdatar.service.RazorpayService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.prepost.PreAuthorize;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StagingRefundReviewControllerTest {
    final JdbcTemplate db = mock(JdbcTemplate.class);
    final AppProperties props = mock(AppProperties.class);
    final RazorpayService gateway = mock(RazorpayService.class);
    final StagingRefundReviewController api = new StagingRefundReviewController(db, props, gateway);
    final String run = "12345-1";

    void configure(String key) {
        when(props.razorpay()).thenReturn(new AppProperties.Razorpay(key, "", "", "https://api.razorpay.com/v1", 0,0,0,0));
    }

    @Test void stagingAndAdminOnly() throws Exception {
        var runner = new ApplicationContextRunner().withBean(JdbcTemplate.class, () -> db)
                .withBean(AppProperties.class, () -> props).withBean(RazorpayService.class, () -> gateway)
                .withUserConfiguration(StagingRefundReviewController.class);
        Class<StagingRefundReviewController> type = StagingRefundReviewController.class;
        runner.withPropertyValues("APP_ENV=staging").run(ctx -> assertTrue(ctx.getBeansOfType(type).isEmpty()));
        var staging = runner.withPropertyValues("spring.profiles.active=staging");
        staging.withPropertyValues("APP_ENV=production").run(ctx -> assertTrue(ctx.getBeansOfType(type).isEmpty()));
        staging.withPropertyValues("APP_ENV=staging").run(ctx -> assertNotNull(ctx.getBean(type)));
        assertEquals("hasRole('ADMIN')", type.getMethod("review",String.class).getAnnotation(PreAuthorize.class).value());
    }

    @Test void onlyExactTestRunsCanReachTheProvider() {
        configure("rzp_live_invalid");
        assertEquals(404, api.review(run).getStatusCode().value());
        configure("rzp_test_example");
        assertEquals(404, api.review("bad").getStatusCode().value());
        verifyNoInteractions(db, gateway);
        assertEquals(404, api.review(run).getStatusCode().value());
        verifyNoInteractions(gateway);
    }

    @Test void onlyGetMethodsAndAggregatesForOneMatchedPayment() {
        configure("rzp_test_example");
        var local = new StagingRefundReviewController.Match("pay_ABC","order_ABC",9,1,0,true,0,false);
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<StagingRefundReviewController.Match>>any(),
                eq("rzptest-" + run),eq("Enterprise E2E " + run))).thenReturn(List.of(local));
        when(gateway.fetchPayment("pay_ABC")).thenReturn(
                new RazorpayService.ProviderPayment("pay_ABC","order_ABC",10000,"INR","captured",null,0,null,true),
                new RazorpayService.ProviderPayment("pay_ABC","order_OTHER",10000,"INR","captured",null,0,null,true));
        when(gateway.fetchRefundsForPayment("pay_ABC")).thenReturn(List.of());
        var response = api.review(run);
        assertEquals(new StagingRefundReviewController.Review(9,1,0,true,0,false,0,true,0),response.getBody());
        assertEquals("no-store",response.getHeaders().getCacheControl());
        assertEquals(502,api.review(run).getStatusCode().value());
        verify(gateway,times(2)).fetchPayment("pay_ABC");
        verify(gateway).fetchRefundsForPayment("pay_ABC");
        verifyNoMoreInteractions(gateway);
    }
}
