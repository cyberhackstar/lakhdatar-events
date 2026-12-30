package com.neelastack.lakhdatar.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class StagingReceiptControllerTest {
    @Test void receiptLookupOnlyExistsInStagingAndRequiresAdmin() throws Exception {
        var runner = new ApplicationContextRunner().withBean(JdbcTemplate.class, () -> org.mockito.Mockito.mock(JdbcTemplate.class))
                .withUserConfiguration(StagingReceiptController.class);
        runner.run(ctx -> assertEquals(0, ctx.getBeansOfType(StagingReceiptController.class).size()));
        runner.withPropertyValues("APP_ENV=production").run(ctx -> assertEquals(0, ctx.getBeansOfType(StagingReceiptController.class).size()));
        runner.withPropertyValues("APP_ENV=staging").run(ctx -> assertNotNull(ctx.getBean(StagingReceiptController.class)));
        assertEquals("hasRole('ADMIN')", StagingReceiptController.class.getMethod("receipts", UUID.class)
                .getAnnotation(PreAuthorize.class).value());
    }
}
