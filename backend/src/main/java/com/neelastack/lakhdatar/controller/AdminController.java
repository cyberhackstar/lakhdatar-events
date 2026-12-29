package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.security.UserPrincipal;
import com.neelastack.lakhdatar.config.AppProperties;
import com.neelastack.lakhdatar.service.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.core.env.Environment;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;
import java.net.URI;
import java.util.Locale;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminController {
    private final AdminService admin;
    private final EventManagementService eventService;
    private final RefundService refunds;
    private final OrganizerAdminService organizerAdmin;
    private final TeamService team;
    private final MfaService mfa;
    private final AdminTicketQueryService ticketQueries;
    private final AppProperties properties;
    private final Environment environment;

    private UserPrincipal p(Authentication a) { return (UserPrincipal) a.getPrincipal(); }

    @GetMapping("/organizers")
    OrganizerAdminService.OrganizerList organizers(Authentication a) {
        UserPrincipal u = p(a); return organizerAdmin.list(u.userId(), u.role());
    }

    /** Organizer name and logo are provided here; the logo is uploaded to Cloudinary and only its URL is stored. */
    @PostMapping(value = "/organizers", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<OrganizerAdminService.OrganizerSummary> createOrganizer(@RequestParam String name,
                                                                          @RequestParam String slug,
                                                                          @RequestParam(required = false) String description,
                                                                          @RequestParam(required = false) String website,
                                                                          @RequestPart(value = "logo", required = false) MultipartFile logo,
                                                                          Authentication a) {
        UserPrincipal u = p(a);
        return ResponseEntity.status(201).body(organizerAdmin.create(name, slug, description, website, logo, u.userId(), u.role()));
    }

    @PostMapping("/security/users/{userId}/mfa/reset")
    @PreAuthorize("hasRole('ADMIN')")
    ResponseEntity<Void> resetUserMfa(@PathVariable UUID userId, Authentication a) {
        mfa.resetForAdmin(userId, p(a).userId());
        return ResponseEntity.noContent().build();
    }

    /** Non-secret staging preflight for automated checkout qualification. Never returns credential values. */
    public record PaymentSafetyView(String environment, String defaultProvider, String razorpayMode,
                                    String cashfreeMode, boolean safeForE2E) {}

    @GetMapping("/qualification/payment-safety")
    @PreAuthorize("hasRole('ADMIN')")
    ResponseEntity<PaymentSafetyView> paymentSafety() {
        String appEnv = environment.getProperty("APP_ENV", "").trim().toLowerCase(Locale.ROOT);
        if (!"staging".equals(appEnv)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);

        var razorpay = properties.razorpay();
        boolean razorpayConfigured = present(razorpay.keyId()) || present(razorpay.keySecret()) || present(razorpay.webhookSecret());
        boolean razorpayTest = razorpayConfigured
                && present(razorpay.keyId()) && razorpay.keyId().startsWith("rzp_test_")
                && present(razorpay.keySecret()) && present(razorpay.webhookSecret())
                && exactHttpsEndpoint(razorpay.baseUrl(), "api.razorpay.com", "/v1");
        String razorpayMode = !razorpayConfigured ? "unconfigured" : razorpayTest ? "test" : "unsafe";

        var cashfree = properties.cashfree();
        boolean cashfreeConfigured = present(cashfree.appId()) || present(cashfree.secretKey());
        boolean cashfreeSandbox = cashfreeConfigured
                && present(cashfree.appId()) && present(cashfree.secretKey())
                && exactHttpsEndpoint(cashfree.baseUrl(), "sandbox.cashfree.com", "/pg");
        String cashfreeMode = !cashfreeConfigured ? "unconfigured" : cashfreeSandbox ? "sandbox" : "unsafe";

        boolean anyConfigured = razorpayConfigured || cashfreeConfigured;
        String configuredDefault = environment.getProperty("DEFAULT_PAYMENT_PROVIDER", "CASHFREE").trim().toUpperCase(Locale.ROOT);
        boolean defaultProviderSafe = "CASHFREE".equals(configuredDefault) ? cashfreeSandbox
                : "RAZORPAY".equals(configuredDefault) && razorpayTest;
        boolean safe = anyConfigured && defaultProviderSafe
                && (!razorpayConfigured || razorpayTest) && (!cashfreeConfigured || cashfreeSandbox);
        if (!"RAZORPAY".equals(configuredDefault) && !"CASHFREE".equals(configuredDefault)) configuredDefault = "UNKNOWN";
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(new PaymentSafetyView("staging", configuredDefault, razorpayMode, cashfreeMode, safe));
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }

    private static boolean exactHttpsEndpoint(String raw, String host, String path) {
        if (!present(raw)) return false;
        try {
            URI uri = URI.create(raw.trim());
            return "https".equalsIgnoreCase(uri.getScheme())
                    && host.equalsIgnoreCase(uri.getHost())
                    && (uri.getPath().equals(path) || uri.getPath().equals(path + "/"))
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null;
        } catch (RuntimeException ex) { return false; }
    }

    @GetMapping("/dashboard") AdminService.Dashboard dashboard(Authentication a) { return admin.dashboard(p(a)); }
    @GetMapping("/events") List<AdminService.EventSummary> events(Authentication a) { return admin.events(p(a)); }
    @GetMapping("/events/cursor") AdminService.EventCursorPage eventsCursor(@RequestParam(defaultValue="") String q,@RequestParam(defaultValue="") String status,@RequestParam(required=false) @jakarta.validation.constraints.Size(max=500) String cursor,@RequestParam(defaultValue="50") @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(100) int size,Authentication a){ return admin.eventCursor(p(a),q,status,cursor,size); }
    @GetMapping("/events/{id}") EventManagementService.AdminEventView event(@PathVariable UUID id, Authentication a) {
        UserPrincipal u = p(a);
        return eventService.getForAdmin(id, u.userId(), u.role());
    }

    @PostMapping("/events")
    ResponseEntity<EventManagementService.CreatedEvent> create(@Valid @RequestBody EventManagementService.CreateEventRequest b, Authentication a) {
        UserPrincipal u = p(a); return ResponseEntity.status(201).body(eventService.create(b, u.userId(), u.role()));
    }

    @GetMapping("/events/{id}/publish-readiness")
    EventManagementService.PublishReadinessView publishReadiness(@PathVariable UUID id, Authentication a) {
        UserPrincipal u = p(a);
        var r = eventService.publishReadiness(id, u.userId(), u.role());
        return new EventManagementService.PublishReadinessView(r.ready(), r.blockers(), r.warnings());
    }

    @PostMapping("/events/{id}/publish")
    ResponseEntity<Void> publish(@PathVariable UUID id, Authentication a) {
        UserPrincipal u = p(a); eventService.publish(id, u.userId(), u.role()); return ResponseEntity.noContent().build();
    }

    @PutMapping("/events/{id}")
    ResponseEntity<Void> update(@PathVariable UUID id, @Valid @RequestBody EventManagementService.UpdateEventRequest b, Authentication a) {
        UserPrincipal u = p(a); eventService.update(id, b, u.userId(), u.role()); return ResponseEntity.noContent().build();
    }
    @PostMapping("/events/{id}/unpublish") ResponseEntity<Void> unpublish(@PathVariable UUID id, Authentication a) { return transition(id, EventManagementService.Transition.UNPUBLISH, a); }
    @PostMapping("/events/{id}/cancel") ResponseEntity<Void> cancel(@PathVariable UUID id, Authentication a) { return transition(id, EventManagementService.Transition.CANCEL, a); }
    @PostMapping("/events/{id}/complete") ResponseEntity<Void> complete(@PathVariable UUID id, Authentication a) { return transition(id, EventManagementService.Transition.COMPLETE, a); }
    @PostMapping("/events/{id}/archive") ResponseEntity<Void> archive(@PathVariable UUID id, Authentication a) { return transition(id, EventManagementService.Transition.ARCHIVE, a); }
    private ResponseEntity<Void> transition(UUID id, EventManagementService.Transition t, Authentication a) {
        UserPrincipal u = p(a); eventService.transition(id, t, u.userId(), u.role()); return ResponseEntity.noContent().build();
    }
    @PutMapping("/events/{id}/offer")
    ResponseEntity<Void> saveOffer(@PathVariable UUID id, @RequestBody com.neelastack.lakhdatar.service.EventOffer offer, Authentication a) {
        UserPrincipal u = p(a); eventService.setOffer(id,offer,u.userId(),u.role()); return ResponseEntity.noContent().build();
    }
    @DeleteMapping("/events/{id}/offer")
    ResponseEntity<Void> removeOffer(@PathVariable UUID id, Authentication a) {
        UserPrincipal u = p(a); eventService.setOffer(id,null,u.userId(),u.role()); return ResponseEntity.noContent().build();
    }
    @PostMapping("/events/{id}/ticket-types")
    ResponseEntity<EventManagementService.TicketTypeCreated> addTicketType(@PathVariable UUID id, @Valid @RequestBody EventManagementService.CreateTicketType b, Authentication a) {
        UserPrincipal u = p(a); return ResponseEntity.status(201).body(eventService.addTicketType(id, b, u.userId(), u.role()));
    }
    @PutMapping("/ticket-types/{id}")
    ResponseEntity<Void> updateTicketType(@PathVariable UUID id, @Valid @RequestBody EventManagementService.UpdateTicketType b, Authentication a) {
        UserPrincipal u = p(a); eventService.updateTicketType(id, b, u.userId(), u.role()); return ResponseEntity.noContent().build();
    }

    public record StaffAssignment(@NotBlank @Email @Size(max=255) String email, @NotBlank @Size(max=80) String gate) {}
    @PostMapping("/events/{id}/staff")
    ResponseEntity<Void> staff(@PathVariable UUID id, @Valid @RequestBody StaffAssignment b, Authentication a) {
        UserPrincipal u = p(a); admin.assignStaff(id, b.email(), b.gate(), u.userId(), u.role()); return ResponseEntity.noContent().build();
    }

    @PutMapping("/events/{id}/staff")
    ResponseEntity<Void> changeGate(@PathVariable UUID id, @Valid @RequestBody StaffAssignment b, Authentication a) {
        UserPrincipal u = p(a); team.changeStaffGate(id, b.email(), b.gate(), u.userId(), u.role()); return ResponseEntity.noContent().build();
    }
    @DeleteMapping("/events/{id}/staff")
    ResponseEntity<Void> removeStaff(@PathVariable UUID id, @RequestParam @Email @Size(max=255) String email, Authentication a) {
        UserPrincipal u = p(a); team.removeStaffAssignment(id, email, u.userId(), u.role()); return ResponseEntity.noContent().build();
    }
    @GetMapping("/events/{id}/team")
    TeamService.EventTeam eventTeam(@PathVariable UUID id, Authentication a) { return team.eventTeam(id, p(a)); }

    /** @deprecated ADMIN-only; use POST /admin/organizers/{slug}/team/staff. */
    @Deprecated
    public record StaffCreate(@NotBlank @Email @Size(max=255) String email, @NotBlank @Size(max=120) String name, @NotBlank @Size(min = 12, max = 128) String password) {}

    public record ManagerCreate(@NotBlank @Email @Size(max=255) String email, @NotBlank @Size(min=2,max=120) String name, @NotBlank @Size(min=12,max=128) String password) {}
    /** @deprecated ADMIN-only; use POST /admin/organizers/{slug}/team/managers. */
    @Deprecated
    @PostMapping("/managers")
    ResponseEntity<Void> createManager(@Valid @RequestBody ManagerCreate b, Authentication a) {
        UserPrincipal u = p(a); admin.createManager(b.email(), b.name(), b.password(), u.userId(), u.role());
        return ResponseEntity.status(201).header("Deprecation", "true").header("Link", "</api/v1/admin/organizers/{slug}/team/managers>; rel=\"successor-version\"").build();
    }

    public record ManagerAssignment(@NotBlank @Email @Size(max=255) String email) {}
    @PostMapping("/events/{id}/managers")
    ResponseEntity<Void> assignManager(@PathVariable UUID id, @Valid @RequestBody ManagerAssignment b, Authentication a) {
        UserPrincipal u = p(a); admin.assignManager(id, b.email(), u.userId(), u.role()); return ResponseEntity.noContent().build();
    }
    @DeleteMapping("/events/{id}/managers")
    ResponseEntity<Void> unassignManager(@PathVariable UUID id, @RequestParam @Email @Size(max=255) String email, Authentication a) {
        UserPrincipal u = p(a); admin.unassignManager(id, email, u.userId(), u.role()); return ResponseEntity.noContent().build();
    }
    @GetMapping("/events/{id}/ticket-types")
    List<AdminService.ManagerTicketType> ticketTypes(@PathVariable UUID id, Authentication a) { return admin.ticketTypesForEvent(id, p(a)); }
    @GetMapping("/events/{id}/managers")
    List<AdminService.ManagerView> managers(@PathVariable UUID id, Authentication a) { return admin.managersForEvent(id, p(a)); }

    /** @deprecated ADMIN-only; use POST /admin/organizers/{slug}/team/staff. */
    @Deprecated
    @PostMapping("/staff")
    ResponseEntity<Void> createStaff(@Valid @RequestBody StaffCreate b, Authentication a) {
        UserPrincipal u = p(a); admin.createStaff(b.email(), b.name(), b.password(), u.userId(), u.role());
        return ResponseEntity.status(201).header("Deprecation", "true").header("Link", "</api/v1/admin/organizers/{slug}/team/staff>; rel=\"successor-version\"").build();
    }

    @PostMapping("/payments/{paymentId}/refund")
    RefundService.RefundResult refund(@PathVariable UUID paymentId, @RequestParam(required = false, defaultValue = "Event cancellation") @Size(max=500) String reason, Authentication a) {
        UserPrincipal u = p(a); return refunds.refund(paymentId, reason, u.userId(), u.role());
    }

    @GetMapping("/events/{eventId}/operations/summary")
    AdminTicketQueryService.OperationsSummary operationsSummary(@PathVariable UUID eventId, Authentication a) {
        return ticketQueries.operationsSummary(eventId, p(a));
    }

    @GetMapping("/events/{eventId}/tickets")
    AdminTicketQueryService.OperationsPage<AdminTicketQueryService.TicketRow> issuedTickets(
            @PathVariable UUID eventId,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            Authentication a) {
        return ticketQueries.tickets(eventId, p(a), q, status, source, page, size);
    }

    @GetMapping("/tickets")
    AdminTicketQueryService.PageView<AdminTicketQueryService.ScopedTicketRow> scopedTickets(
            @RequestParam(required = false) UUID eventId,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int size,
            Authentication a) {
        return ticketQueries.scopedTickets(p(a), eventId, q, status, source, page, size);
    }

    @GetMapping("/tickets/cursor")
    AdminTicketQueryService.CursorPage<AdminTicketQueryService.ScopedTicketRow> scopedTicketsCursor(@RequestParam(required=false) UUID eventId,
            @RequestParam(defaultValue="") String q,@RequestParam(defaultValue="") String status,@RequestParam(defaultValue="") String source,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="50") @Min(1) @Max(100) int size,Authentication a){
        return ticketQueries.scopedTicketsCursor(p(a),eventId,q,status,source,cursor,size);
    }

    @GetMapping("/events/{eventId}/tickets/cursor")
    AdminTicketQueryService.CursorPage<AdminTicketQueryService.TicketRow> issuedTicketsCursor(@PathVariable UUID eventId,
            @RequestParam(defaultValue="") String q,@RequestParam(defaultValue="") String status,@RequestParam(defaultValue="") String source,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="50") @Min(1) @Max(100) int size,Authentication a){
        return ticketQueries.ticketsCursor(eventId,p(a),q,status,source,cursor,size);
    }

    @GetMapping("/events/{eventId}/orders")
    AdminTicketQueryService.OperationsPage<AdminTicketQueryService.OrderRow> eventOrders(
            @PathVariable UUID eventId,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            Authentication a) {
        return ticketQueries.orders(eventId, p(a), q, status, page, size);
    }

    @GetMapping("/events/{eventId}/orders/cursor")
    AdminTicketQueryService.CursorPage<AdminTicketQueryService.OrderRow> eventOrdersCursor(@PathVariable UUID eventId,
            @RequestParam(defaultValue="") String q,@RequestParam(defaultValue="") String status,@RequestParam(required=false) String cursor,
            @RequestParam(defaultValue="50") @Min(1) @Max(100) int size,Authentication a){
        return ticketQueries.ordersCursor(eventId,p(a),q,status,cursor,size);
    }

    @GetMapping(value = "/events/{eventId}/attendees.csv", produces = "text/csv")
    ResponseEntity<StreamingResponseBody> csv(@PathVariable UUID eventId, Authentication a) {
        StreamingResponseBody body = output -> {
            java.io.Writer writer = new java.io.BufferedWriter(new java.io.OutputStreamWriter(output, java.nio.charset.StandardCharsets.UTF_8));
            admin.writeAttendeesCsv(eventId, p(a), writer);
            writer.flush();
        };
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=attendees.csv")
                .header("Cache-Control", "no-store, private")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(body);
    }
}
