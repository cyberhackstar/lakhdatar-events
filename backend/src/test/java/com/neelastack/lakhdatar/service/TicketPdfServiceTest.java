package com.neelastack.lakhdatar.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TicketPdfServiceTest {
    @Mock
    private TicketQueryService tickets;

    @Test
    void generatesValidPdfWithServerGeneratedQrImageInHeadlessRuntime() throws Exception {
        UUID ticketId = UUID.randomUUID();
        String qrDataUri = pngDataUri();
        BrandService.BrandView brand = new BrandService.BrandView(
                null, "Test Organizer", "BOTH", null, null,
                "#111111", "#FFFFFF", true, "Neelastack", null,
                "https://neelastack.com", false, null, null, null, null);
        TicketQueryService.TicketView view = new TicketQueryService.TicketView(
                ticketId, "TKT-000001", "ISSUED", "Guest ₹ 😀", "Enterprise Test Event",
                Instant.parse("2026-12-01T18:30:00Z"), Instant.parse("2026-12-01T21:30:00Z"),
                "Test Venue", "Jaipur, Rajasthan", "General", 99900L, "INR", null,
                "ONLINE_PAYMENT", null, 1, 2, qrDataUri, brand, false, "Asia/Kolkata");
        when(tickets.get(ticketId, "test-token")).thenReturn(view);

        byte[] pdf = new TicketPdfService(tickets).generate(ticketId, "test-token");

        assertNotNull(pdf);
        assertTrue(pdf.length > 1000, "ticket PDF should contain real PDF content");
        assertEquals('%', (char) pdf[0]);
        assertEquals('P', (char) pdf[1]);
        assertEquals('D', (char) pdf[2]);
        assertEquals('F', (char) pdf[3]);
        assertEquals('-', (char) pdf[4]);

        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertEquals(1, document.getNumberOfPages());
            var page = new PDFRenderer(document).renderImage(0, 2);
            var bitmap = new BinaryBitmap(new HybridBinarizer(new BufferedImageLuminanceSource(page)));
            assertEquals(SAMPLE_CODE, new QRCodeReader().decode(bitmap).getText());
            String text = new PDFTextStripper().getText(document);
            assertTrue(text.contains("2 Dec 2026"));
            assertFalse(text.contains("test-token"));
            int imageCount = 0;
            for (var name : document.getPage(0).getResources().getXObjectNames()) {
                if (document.getPage(0).getResources().getXObject(name)
                        instanceof org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject) {
                    imageCount++;
                }
            }
            assertEquals(1, imageCount, "ticket PDF must embed the gate QR image");
        }
    }

    @Test
    void refusesToGenerateCustomerPdfWhenTheServerQrPayloadIsInvalid() {
        UUID ticketId = UUID.randomUUID();
        BrandService.BrandView brand = new BrandService.BrandView(
                null, "Test Organizer", "BOTH", null, null,
                "#111111", "#FFFFFF", true, "Neelastack", null,
                "https://neelastack.com", false, null, null, null, null);
        TicketQueryService.TicketView view = new TicketQueryService.TicketView(
                ticketId, "TKT-000002", "ISSUED", "Guest", "Enterprise Test Event",
                Instant.parse("2026-12-01T18:30:00Z"), Instant.parse("2026-12-01T21:30:00Z"),
                null, null, "General", 1000L, "INR", null, "ONLINE_PAYMENT", null,
                1, 1, "data:image/png;base64,not-a-png", brand, false, "Asia/Kolkata");
        when(tickets.get(ticketId, "test-token")).thenReturn(view);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new TicketPdfService(tickets).generate(ticketId, "test-token"));
        assertEquals("Ticket PDF generation failed", ex.getMessage());
        assertNotNull(ex.getCause());
    }


    private static final String SAMPLE_CODE = "SAMPLE-" + "1234567890".repeat(8);

    private static String pngDataUri() throws Exception {
        var bits = new QRCodeWriter().encode(SAMPLE_CODE, BarcodeFormat.QR_CODE, 420, 420);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MatrixToImageWriter.writeToStream(bits, "PNG", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
