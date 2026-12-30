package com.neelastack.lakhdatar.service;

import lombok.RequiredArgsConstructor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

/** Generates the canonical ticket PDF server-side. No customer bearer token is ever embedded in the PDF. */
@Service
@RequiredArgsConstructor
public class TicketPdfService {
    private final TicketQueryService tickets;

    public byte[] generate(java.util.UUID ticketId, String token) {
        TicketQueryService.TicketView t = tickets.get(ticketId, token);
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                final PDType1Font regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
                final PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
                float w = page.getMediaBox().getWidth();
                boolean active = "ISSUED".equals(t.status());
                setNonStrokingRgb(cs, 243, 241, 236);
                cs.addRect(0, 0, w, page.getMediaBox().getHeight());
                cs.fill();
                setNonStrokingRgb(cs, 255, 255, 255);
                cs.addRect(32, 60, w - 64, 730);
                cs.fill();
                setNonStrokingRgb(cs, 32, 29, 76);
                cs.addRect(32, 620, w - 64, 170);
                cs.fill();
                setStrokingRgb(cs, 78, 69, 139);
                for (int r = 16; r <= 160; r += 9) {
                    float x = w - 32;
                    cs.moveTo(x - r, 620);
                    cs.curveTo(x - r, 620 + .552f * r, x - .552f * r, 620 + r, x, 620 + r);
                    cs.stroke();
                }
                setNonStrokingRgb(cs, 255, 180, 135);
                cs.addRect(32, 614, w - 64, 6);
                cs.fill();
                text(cs, bold, 15, 58, 757, "neelaEvents");
                text(cs, bold, 10, 412, 757, "PASS   " + t.ticketPosition() + "   /   " + t.orderTicketCount());
                setNonStrokingRgb(cs, 255, 255, 255);
                lines(cs, bold, 25, 58, 711, 470, 2, safe(t.eventName(), "Event"));
                text(cs, bold, 13, 58, 644, PassTime.format(t.startsAt(), t.timezone()));

                setNonStrokingRgb(cs, 32, 29, 76);
                text(cs, bold, 9, 58, 575, "ADMISSION");
                lines(cs, bold, 16, 58, 550, 470, 2, safe(t.ticketType(), "Ticket"));
                text(cs, bold, 9, 58, 498, "GUEST");
                lines(cs, bold, 13, 58, 478, 470, 2, safe(t.attendeeName(), "Guest"));
                text(cs, bold, 9, 58, 431, "VENUE");
                lines(cs, bold, 13, 58, 411, 470, 2, safe(t.venueName(), "Venue to be announced"));
                lines(cs, regular, 11, 58, 371, 470, 3, t.venueAddress());

                setStrokingRgb(cs, 191, 186, 206);
                cs.setLineDashPattern(new float[]{5, 4}, 0);
                cs.moveTo(32, 313);
                cs.lineTo(w - 32, 313);
                cs.stroke();
                text(cs, bold, 11, 58, 272, active ? "ADMIT ONE" : t.status().replace('_', ' '));
                lines(cs, bold, 13, 58, 241, 238, 2, t.ticketNumber());
                lines(cs, regular, 11, 58, 190, 236, 2, t.brand().organizerName());
                text(cs, regular, 10, 58, 151, "COMPLIMENTARY_MANAGER".equals(t.source())
                        ? "Complimentary - manager issued" : "Digital admission pass");
                text(cs, regular, 10, 58, 126, active ? "Show this code at the gate. Keep it private." : "This pass cannot be used for entry.");
                if (active) {
                    byte[] qrBytes = decodeQr(t.qrDataUri());
                    if (qrBytes == null || qrBytes.length == 0) {
                        throw new IllegalStateException("Ticket QR image is missing or invalid");
                    }
                    PDImageXObject qrImage = PDImageXObject.createFromByteArray(doc, qrBytes, "ticket-qr.png");
                    cs.drawImage(qrImage, 316, 89, 204, 204);
                }
                lines(cs, regular, 9, 58, 78, 470, 1, "neelaEvents by " + safe(t.brand().technologyPartnerName(), "Neelastack"));
            }
            doc.save(out);
            return out.toByteArray();
        } catch (Exception ex) {
            throw new IllegalStateException("Ticket PDF generation failed", ex);
        }
    }

    /**
     * Applies an RGB color using PDFBox's normalized 0..1 component contract.
     * Keeping the conversion here prevents accidental use of 0..255 values with
     * the float overloads, which would fail at runtime in PDFBox 3.x.
     */
    private static void setNonStrokingRgb(PDPageContentStream cs, int red, int green, int blue) throws IOException {
        cs.setNonStrokingColor(normalizeColorComponent(red), normalizeColorComponent(green),
                normalizeColorComponent(blue));
    }

    private static void setStrokingRgb(PDPageContentStream cs, int red, int green, int blue) throws IOException {
        cs.setStrokingColor(normalizeColorComponent(red), normalizeColorComponent(green),
                normalizeColorComponent(blue));
    }

    private static float normalizeColorComponent(int component) {
        if (component < 0 || component > 255) {
            throw new IllegalArgumentException("RGB component must be within 0..255");
        }
        return component / 255f;
    }

    // Bound each field to its own block, even for unbroken booking references.
    private static void lines(PDPageContentStream cs, PDType1Font font, float size, float x, float y,
                              float width, int rows, String value) throws IOException {
        String rest = ascii(value).trim();
        float limit = width * 1000 / size;
        for (int row = 0; row < rows && !rest.isEmpty(); row++) {
            int end = 0;
            float used = 0;
            while (end < rest.length()) {
                used += font.getStringWidth(rest.substring(end, end + 1));
                if (used > limit) break;
                end++;
            }
            if (end < rest.length() && row == rows - 1) {
                String part = rest.substring(0, end);
                while (!part.isEmpty() && font.getStringWidth(part + "...") > limit)
                    part = part.substring(0, part.length() - 1);
                text(cs, font, size, x, y, part + "...");
                return;
            }
            int space = rest.lastIndexOf(' ', end);
            if (end < rest.length() && space > 0) end = space;
            text(cs, font, size, x, y, rest.substring(0, end));
            rest = rest.substring(end).stripLeading();
            y -= size * 1.2f;
        }
    }

    private static void text(PDPageContentStream cs, PDType1Font font, float size, float x, float y, String value) throws IOException {
        cs.beginText(); cs.setFont(font, size); cs.newLineAtOffset(x, y); cs.showText(ascii(value)); cs.endText();
    }

    private static byte[] decodeQr(String dataUri) {
        if (dataUri == null) return null;
        int comma = dataUri.indexOf(',');
        if (comma < 0) return null;
        try { return Base64.getDecoder().decode(dataUri.substring(comma + 1)); }
        catch (IllegalArgumentException ignored) { return null; }
    }

    private static String safe(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }

    /** Standard 14 fonts are intentionally used so the PDF has no external-font deployment dependency. */
    private static String ascii(String value) {
        if (value == null) return "";
        return value.replace("₹", "INR ").replaceAll("[^\\x20-\\x7E]", "?");
    }
}
