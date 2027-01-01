package com.neelastack.lakhdatar.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import java.util.UUID;
import java.util.List;
import org.springframework.jdbc.core.RowMapper;
import static org.mockito.Mockito.*;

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

    @Test void historyRequiresOneExactOrderAndDoesNotRelaxFreshReceipts() throws Exception {
        assertEquals("hasRole('ADMIN')", StagingReceiptController.class.getMethod("history", String.class, UUID.class)
                .getAnnotation(PreAuthorize.class).value());
        var db = mock(JdbcTemplate.class);
        var controller = new StagingReceiptController(db);
        var id = UUID.randomUUID();
        var record = new StagingReceiptController.Receipts(true,true);
        assertEquals(404, controller.history("wrong",id).getStatusCode().value());
        verifyNoInteractions(db);
        when(db.query(contains("r.provider_refund_id"), org.mockito.ArgumentMatchers.<RowMapper<StagingReceiptController.Receipts>>any(),
                eq(id), eq("rzptest-1234-1"), eq("Enterprise E2E 1234-1")))
                .thenReturn(List.of(),List.of(record,record),List.of(record));
        assertEquals(404, controller.history("1234-1",id).getStatusCode().value());
        assertEquals(404, controller.history("1234-1",id).getStatusCode().value());
        var response = controller.history("1234-1",id);
        assertEquals(record,response.getBody());
        assertEquals("no-store",response.getHeaders().getCacheControl());
    }
}
