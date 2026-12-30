package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.*;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Event isolation, visibility and catalogue filtering against a real PostgreSQL. */
@Tag("integration")
@Import(IntegrationPaymentGatewayConfiguration.class)
class MultiEventCatalogIntegrationTest extends AbstractPostgresIntegrationTest {

    // Payment provisioning requires a distributed lock after the database hold commits.
    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void checkoutRedis(DynamicPropertyRegistry properties) {
        properties.add("spring.data.redis.host", redis::getHost);
        properties.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @org.springframework.test.context.bean.override.mockito.MockitoBean private TransferMailer transferMail;
    @Autowired private TicketTransferService transfers;
    @Autowired private AccessTokenService access;
    @Autowired private QrCredentialService qr;
    @Autowired private TicketQueryService views;

    @Test void acceptedTransferRevokesBuyerLinksAndRetainsSeat() {
        var e = event(organizer("handoff"),"concert",Enums.EventStatus.PUBLISHED,4,"Jaipur","Music");
        var tier = type(e,"Front",10000,12);
        tier.setSeatsPerRow(4);
        types.saveAndFlush(tier);
        String key = UUID.randomUUID().toString();
        var pending = checkout.checkout(seatRequest(e,tier,key,"B3"));
        var payment = payments.findByProviderOrderId(pending.providerOrderId()).orElseThrow();
        var captured = new PaymentGatewayProvider.ProviderPayment("transfer-" + UUID.randomUUID(),
                pending.providerOrderId(),10000,"INR","captured",null,0,null,true);
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(payment.getId(),captured).status());
        var original = tickets.findByOrderIdOrderByTicketNumberAsc(payment.getOrderId()).getFirst();
        UUID id = original.getPublicId();
        String credential = access.issue(id);
        String owner = key+"@example.org";
        String recipient = "guest@example.org";
        var messages = new java.util.ArrayList<UUID>();
        org.mockito.Mockito.doAnswer(call -> {
            boolean buyer = call.getArgument(3);
            assertEquals(buyer ? owner : recipient, (String)call.getArgument(0));
            messages.add(call.getArgument(2));
            return null;
        }).when(transferMail).send(org.mockito.Mockito.anyString(),org.mockito.Mockito.anyString(),
                org.mockito.Mockito.any(UUID.class),org.mockito.Mockito.anyBoolean());
        assertThrows(ApiException.class, () -> transfers.request(id,"invalid",key));
        transfers.request(id,credential,key);
        transfers.invite(messages.get(0),recipient);
        transfers.cancel(messages.get(0));
        assertThrows(ApiException.class, () -> transfers.accept(messages.get(1),"Guest"));
        assertTrue(views.get(id,credential).transferable());
        transfers.request(id,credential,key);
        transfers.invite(messages.get(2),recipient);
        assertThrows(ApiException.class, () -> transfers.accept(messages.get(2),"Wrong token"));
        var pass = transfers.accept(messages.get(3),"Guest");
        assertNotEquals(id,pass.ticketId());
        assertTrue(tickets.findByPublicId(id).isEmpty());
        assertThrows(ApiException.class, () -> views.get(id,credential));
        var fresh = tickets.findByPublicId(pass.ticketId()).orElseThrow();
        assertEquals("B3",fresh.getSeatLabel());
        assertEquals(original.getId(),fresh.getId());
        assertFalse(qr.verifyCredential(qr.credentialFor(id),pass.ticketId(),fresh.getQrCredentialHash()));
        assertTrue(qr.verifyCredential(qr.credentialFor(pass.ticketId()),pass.ticketId(),fresh.getQrCredentialHash()));
        assertFalse(views.get(pass.ticketId(),pass.accessToken()).transferable());
        assertTrue(checkout.findForRecovery(pending.orderNumber(),owner).tickets().isEmpty());
        assertEquals(pass.ticketId(),transfers.accept(messages.get(3),"Other").ticketId());
        assertEquals("Guest",tickets.findById(original.getId()).orElseThrow().getAttendeeName());
        assertThrows(ApiException.class, () -> transfers.cancel(messages.get(2)));
        assertThrows(ApiException.class, () -> transfers.request(pass.ticketId(),pass.accessToken(),key));
    }

    @Autowired private RateLimitService rateLimits;

    @Test void alertsRequireConsentAndEnoughInventoryAndRetryFailedMail() {
        var outbox = new java.util.ArrayList<TicketAlertService.Delivery>();
        var mail = new TicketAlertMailer(null) {
            boolean fail = true;
            @Override boolean enabled() { return true; }
            @Override void send(TicketAlertService.Delivery item) {
                if (item.confirmed() && fail) {
                    fail = false;
                    throw new org.springframework.mail.MailSendException("test");
                }
                outbox.add(item);
            }
        };
        var alerts = new TicketAlertService(jdbc,rateLimits,mail);
        var e = event(organizer("alerts"),"show",Enums.EventStatus.PUBLISHED,2,"Jaipur","Music");
        var t = type(e,"Balcony",10000,10);
        t.setMinPerOrder(2);
        t.setReservedQuantity(10);
        types.saveAndFlush(t);
        String client = UUID.randomUUID().toString();
        alerts.join(t.getPublicId(),"Test@example.org",client);
        alerts.join(t.getPublicId(),"test@example.org",client);
        alerts.join(t.getPublicId(),"cancel@example.org",client);
        alerts.join(t.getPublicId(),"expire@example.org",client);
        alerts.processBatch();
        alerts.processBatch();
        assertEquals(3,outbox.size());
        assertTrue(outbox.stream().noneMatch(TicketAlertService.Delivery::confirmed));
        for (var message:outbox) {
            if (message.email().startsWith("expire")) {
                jdbc.update("update ticket_alerts set created_at=now()-interval '25 hours' where token=?",message.token());
                assertThrows(ApiException.class, () -> alerts.manage(message.token(),true));
            } else {
                alerts.manage(message.token(),true);
                if (message.email().startsWith("cancel")) alerts.manage(message.token(),false);
            }
        }
        jdbc.update("update ticket_types set reserved_quantity=9 where id=?",t.getId());
        alerts.processBatch();
        assertEquals(3,outbox.size());
        jdbc.update("update ticket_types set reserved_quantity=8,status='PAUSED' where id=?",t.getId());
        alerts.processBatch();
        assertTrue(mail.fail);
        jdbc.update("update ticket_types set status='ACTIVE' where id=?",t.getId());
        assertThrows(ApiException.class, () -> alerts.join(t.getPublicId(),"new@example.org",client));
        alerts.processBatch();
        assertFalse(mail.fail);
        alerts.processBatch();
        assertEquals(3,outbox.size());
        jdbc.update("update ticket_alerts set next_attempt=now() where ticket_type_id=?",t.getId());
        alerts.processBatch();
        alerts.processBatch();
        assertEquals(4,outbox.size());
        assertTrue(outbox.getLast().confirmed());
        assertEquals("test@example.org",outbox.getLast().email());
        assertEquals(0,jdbc.queryForObject("select count(*) from ticket_alerts where ticket_type_id=?",Integer.class,t.getId()));
        alerts.stop();
    }

    @Autowired private PublicEventService publicEvents;
    @Autowired private EventManagementService management;
    @Autowired private OrganizerRepository organizers;
    @Autowired private UserRepository users;
    @Autowired private EventRepository events;
    @Autowired private TicketTypeRepository types;
    @Autowired private VenueRepository venues;
    @Autowired private TicketReservationService reservations;

    
    @Autowired private TicketRepository tickets;
    @Autowired private OrderRepository orders;
    @Autowired private OrderItemRepository orderItems;

    @Test
    void trendingUsesValidOnlineTicketsAndScopesByCity() {
        String city = "City-" + UUID.randomUUID();
        var org = organizer("chart");
        var first = event(org, "first", Enums.EventStatus.PUBLISHED, 2, city, "Music");
        var second = event(org, "second", Enums.EventStatus.PUBLISHED, 3, city, "Music");
        for (var e : List.of(first, second)) {
            var pass = type(e, "General", 10000L, 50);
            Order order = new Order();
            order.setOrderNumber("LK-" + UUID.randomUUID());
            order.setEventId(e.getId());
            order.setCustomerName("Guest");
            order.setCustomerEmail("guest@example.com");
            order.setTotalMinorUnits(20000L);
            order.setStatus(Enums.OrderStatus.CONFIRMED);
            order.setIdempotencyKey(UUID.randomUUID().toString());
            orders.saveAndFlush(order);
            OrderItem item = new OrderItem();
            item.setOrderId(order.getId());
            item.setTicketTypeId(pass.getId());
            item.setQuantity(2);
            item.setUnitPriceMinor(10000L);
            item.setSubtotalMinor(20000L);
            orderItems.saveAndFlush(item);
            for (int i = 0; i < 2; i++) {
                Ticket ticket = new Ticket();
                ticket.setOrderId(order.getId());
                ticket.setOrderItemId(item.getId());
                ticket.setEventId(e.getId());
                ticket.setTicketTypeId(pass.getId());
                ticket.setTicketNumber("LK-" + UUID.randomUUID());
                ticket.setQrCredentialHash(UUID.randomUUID().toString());
                if (e == first && i == 0) ticket.setStatus(Enums.TicketStatus.REFUNDED);
                tickets.saveAndFlush(ticket);
            }
        }
        assertEquals(List.of(second.getSlug(), first.getSlug()),
                publicEvents.trending(city).stream().map(PublicEventService.EventCard::slug).toList());
        assertTrue(publicEvents.trending("Other-" + city).isEmpty());
    }

    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired private OrderService checkout;
    @Autowired private TicketReservationRepository holds;
    @Autowired private PaymentRepository payments;

    private OrderService.CheckoutRequest seatRequest(Event e, TicketType t, String key, String seat) {
        return new OrderService.CheckoutRequest(e.getPublicId(), "Seat Test", key + "@example.org",
                "9876543210", key, List.of(new OrderService.CheckoutItem(t.getPublicId(), 1, List.of(seat))), key);
    }

    @Test void offersRecheckPriceReleaseRejectedHoldsAndKeepConfirmedAmounts() {
        User admin = new User();
        admin.setEmail("promo-" + UUID.randomUUID() + "@test.invalid");
        admin.setPasswordHash("test-only");
        admin.setFullName("Offers Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        Long actor = users.saveAndFlush(admin).getId();
        var e = event(organizer("promo"),"promo",Enums.EventStatus.PUBLISHED,4,"Jaipur","Music");
        var t = type(e,"VIP",10003L,12);
        var offer = new EventOffer("early20",20,20000L,Instant.now().plusSeconds(1800));
        assertThrows(ApiException.class, () -> management.setOffer(e.getPublicId(),offer,actor,"EVENT_MANAGER"));
        management.setOffer(e.getPublicId(),offer,actor,"ADMIN");
        var lines = List.of(new OrderService.CheckoutItem(t.getPublicId(),2,null));
        String key = UUID.randomUUID().toString();
        assertEquals("OFFER_INELIGIBLE",assertThrows(ApiException.class, () -> checkout.quoteOffer(e.getPublicId(),
                "EARLY20",List.of(new OrderService.CheckoutItem(t.getPublicId(),1,null)),key)).code());
        var quote = checkout.quoteOffer(e.getPublicId()," early20 ",lines,key);
        assertEquals(16006L,quote.payableMinor());
        assertEquals(0,types.findById(t.getId()).orElseThrow().getReservedQuantity());
        var req = new OrderService.CheckoutRequest(e.getPublicId(),"Buyer",key+"@example.org","9876543210",
                key,lines,key,"EARLY20",quote.payableMinor());
        management.setOffer(e.getPublicId(),new EventOffer("EARLY20",10,0,offer.expiresAt()),actor,"ADMIN");
        assertEquals("PRICE_CHANGED",assertThrows(ApiException.class, () -> checkout.checkout(req)).code());
        assertTrue(orders.findByIdempotencyKey(key).isEmpty());
        assertEquals(0,types.findById(t.getId()).orElseThrow().getReservedQuantity());
        management.setOffer(e.getPublicId(),offer,actor,"ADMIN");
        var response = checkout.checkout(req);
        assertEquals(16006L,response.amountMinorUnits());
        var order = orders.findByIdempotencyKey(key).orElseThrow();
        assertEquals(4000L,order.getDiscountMinor());
        assertEquals(8003L,orderItems.findByOrderId(order.getId()).getFirst().getUnitPriceMinor());
        management.setOffer(e.getPublicId(),null,actor,"ADMIN");
        assertEquals("OFFER_INVALID",assertThrows(ApiException.class, () -> checkout.quoteOffer(e.getPublicId(),"early20",lines,key)).code());
        assertEquals(response.orderNumber(),checkout.checkout(req).orderNumber());
        var payment = payments.findByOrderId(order.getId()).orElseThrow();
        var captured = new PaymentGatewayProvider.ProviderPayment("test-" + UUID.randomUUID(),
                response.providerOrderId(), 16006L, "INR", "captured", null, 0, null, true);
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(payment.getId(),captured).status());
        var report = management.getForAdmin(e.getPublicId(),actor,"ADMIN");
        assertEquals(new EventOffer.Summary(1,16006,4000),report.offerSummary());
        assertEquals(new EventManagementService.EventInsights(16006,0,16006,16006,1,0,2,12),report.insights());
    }

    @Test void simultaneousSeatCheckoutExpiryAndFulfilment() throws Exception {
        var e = event(organizer("seated"), "seated", Enums.EventStatus.PUBLISHED, 4, "Jaipur", "Music");
        var t = type(e, "Front", 10000L, 12);
        t.setSeatsPerRow(4);
        types.saveAndFlush(t);
        var start = new java.util.concurrent.CountDownLatch(1);
        var keys = List.of(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        String winner = null;
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var futures = keys.stream().map(key -> pool.submit(() -> {
                start.await();
                try {
                    checkout.checkout(seatRequest(e, t, key, "B2"));
                    return key;
                } catch (ApiException ex) {
                    assertEquals("SEAT_TAKEN", ex.code());
                    return "";
                }
            })).toList();
            start.countDown();
            for (var future : futures) {
                var result = future.get(30, java.util.concurrent.TimeUnit.SECONDS);
                if (!result.isEmpty()) { assertNull(winner); winner = result; }
            }
        }
        assertNotNull(winner);
        assertEquals(java.util.Set.of("B2"), publicEvents.occupiedSeats(t.getPublicId()));
        assertEquals(1, types.findById(t.getId()).orElseThrow().getReservedQuantity());
        var changed = seatRequest(e, t, winner, "B3");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ApiException.class, () -> checkout.checkout(changed)).code());
        var old = orders.findByIdempotencyKey(winner).orElseThrow();
        var hold = holds.findByOrderIdOrderByIdAsc(old.getId()).getFirst();
        // Move both timestamps together to simulate elapsed time without violating the expiry invariant.
        assertEquals(1, jdbc.update("update ticket_reservations set created_at = now() - interval '21 minutes', " +
                "expires_at = now() - interval '1 minute' where id = ?", hold.getId()));
        reservations.expireReservationAndOrder(hold.getId());
        assertTrue(publicEvents.occupiedSeats(t.getPublicId()).isEmpty());
        var fresh = checkout.checkout(seatRequest(e, t, UUID.randomUUID().toString(), "B2"));
        var previous = payments.findByOrderId(old.getId()).orElseThrow();
        var late = new PaymentGatewayProvider.ProviderPayment("late-" + UUID.randomUUID(),
                previous.getProviderOrderId(), 10000L, "INR", "captured", null, 0, null, true);
        assertEquals("REFUND_PENDING", checkout.reconcileCapturedPayment(previous.getId(), late).status());
        assertTrue(tickets.findByOrderIdOrderByTicketNumberAsc(old.getId()).isEmpty());
        assertEquals(java.util.Set.of("B2"), publicEvents.occupiedSeats(t.getPublicId()));
        var payment = payments.findByProviderOrderId(fresh.providerOrderId()).orElseThrow();
        var captured = new PaymentGatewayProvider.ProviderPayment("test-" + UUID.randomUUID(),
                fresh.providerOrderId(), 10000L, "INR", "captured", null, 0, null, true);
        assertEquals("FULFILLED", checkout.reconcileCapturedPayment(payment.getId(), captured).status());
        assertEquals("B2", tickets.findByOrderIdOrderByTicketNumberAsc(payment.getOrderId()).getFirst().getSeatLabel());
        assertEquals(java.util.Set.of("B2"), publicEvents.occupiedSeats(t.getPublicId()));
    }

    private Organizer organizer(String prefix) {
        Organizer o = new Organizer();
        o.setName(prefix + " Org");
        o.setSlug(prefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        return organizers.saveAndFlush(o);
    }

    private Event event(Organizer o, String slugPrefix, Enums.EventStatus status, int startDays, String city, String category) {
        Venue v = new Venue();
        v.setOrganizerId(o.getId()); v.setName("Hall"); v.setCity(city);
        v = venues.saveAndFlush(v);
        Event e = new Event();
        e.setOrganizerId(o.getId()); e.setVenueId(v.getId());
        e.setName(slugPrefix); e.setSlug(slugPrefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        e.setStartsAt(Instant.now().plusSeconds(startDays * 86_400L));
        e.setStatus(status); e.setCurrency("INR"); e.setCategory(category); e.setPaymentProvider(Enums.PaymentProvider.RAZORPAY);
        return events.saveAndFlush(e);
    }

    private TicketType type(Event e, String name, long price, int qty) {
        TicketType t = new TicketType();
        t.setEventId(e.getId()); t.setName(name); t.setPriceMinorUnits(price); t.setCurrency("INR");
        t.setTotalQuantity(qty); t.setMinPerOrder(1); t.setMaxPerOrder(5);
        return types.saveAndFlush(t);
    }

    private PublicEventService.Filter byOrganizer(Organizer o) {
        return new PublicEventService.Filter(null, null, null, o.getSlug(), null, null, null, null, null);
    }

    @Test void earlyPricingMatchesSearchCouponsAndLockedOrdersAcrossCutoff() {
        User admin = new User();
        admin.setEmail("pricing-" + UUID.randomUUID() + "@test.invalid");
        admin.setPasswordHash("test-only");
        admin.setFullName("Pricing Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        Long actor = users.saveAndFlush(admin).getId();
        var org = organizer("early");
        var e = event(org,"show",Enums.EventStatus.PUBLISHED,5,"Jaipur","Music");
        Instant until = Instant.now().plusSeconds(3600);
        var bad = new EventManagementService.CreateTicketType("VIP","",10000L,10,1,5,null,null,null,11000L,until);
        assertEquals("INVALID_EARLY_PRICE",assertThrows(ApiException.class,
                () -> management.addTicketType(e.getPublicId(),bad,actor,"ADMIN")).code());
        var section = new EventManagementService.CreateTicketType("VIP","",10000L,10,1,5,null,null,null,8000L,until);
        management.addTicketType(e.getPublicId(),section,actor,"ADMIN");
        var filter = new PublicEventService.Filter(null,null,null,org.getSlug(),null,null,null,7500L,8500L);
        assertEquals(8000L,publicEvents.list(filter,0,10).items().getFirst().startingPriceMinor());
        var detail = publicEvents.getBySlug(e.getSlug());
        var pass = detail.ticketTypes().getFirst();
        assertEquals(10000L,pass.regularPriceMinor());
        assertEquals(8000L,pass.priceMinorUnits());
        var lines = List.of(new OrderService.CheckoutItem(pass.id(),2,null));
        String key = UUID.randomUUID().toString();
        management.setOffer(e.getPublicId(),new EventOffer("SAVE10",10,0,until),actor,"ADMIN");
        var quote = checkout.quoteOffer(e.getPublicId(),"SAVE10",lines,key);
        assertEquals(16000L,quote.subtotalMinor());
        assertEquals(14400L,quote.payableMinor());
        var request = new OrderService.CheckoutRequest(e.getPublicId(),"Buyer",key+"@example.org","9876543210",
                key,lines,key,"SAVE10",quote.payableMinor());
        var hold = checkout.checkout(request);
        assertEquals(14400L,hold.amountMinorUnits());
        var order = orders.findByIdempotencyKey(key).orElseThrow();
        assertEquals(7200L,orderItems.findByOrderId(order.getId()).getFirst().getUnitPriceMinor());
        jdbc.update("update ticket_types set early_ends_at=now()-interval '1 second' where public_id=?",pass.id());
        assertEquals(0,publicEvents.list(filter,0,10).total());
        assertEquals(10000L,publicEvents.getBySlug(e.getSlug()).startingPriceMinor());
        assertEquals(14400L,checkout.checkout(request).amountMinorUnits());
        String newKey = UUID.randomUUID().toString();
        var stale = new OrderService.CheckoutRequest(e.getPublicId(),"Buyer",newKey+"@example.org","9876543210",
                newKey,lines,newKey,null,16000L);
        assertEquals("PRICE_CHANGED",assertThrows(ApiException.class,() -> checkout.checkout(stale)).code());
        assertTrue(orders.findByIdempotencyKey(newKey).isEmpty());
        assertEquals(2,types.findByPublicId(pass.id()).orElseThrow().getReservedQuantity());
        var clear = new EventManagementService.UpdateTicketType(null,null,null,null,null,null,null,null,null,
                null,null,null,null,true);
        management.updateTicketType(pass.id(),clear,actor,"ADMIN");
        assertNull(types.findByPublicId(pass.id()).orElseThrow().getEarlyPriceMinor());
    }

    @Test void listingShowsOnlyPublishedEventsOfTheRequestedOrganizer() {
        Organizer a = organizer("iso-a"), b = organizer("iso-b");
        Event pub = event(a, "pub", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        event(a, "draft", Enums.EventStatus.DRAFT, 6, "Jaipur", "Music");
        event(a, "unpub", Enums.EventStatus.UNPUBLISHED, 7, "Jaipur", "Music");
        event(a, "arch", Enums.EventStatus.ARCHIVED, 8, "Jaipur", "Music");
        event(b, "other", Enums.EventStatus.PUBLISHED, 5, "Delhi", "Music");
        type(pub, "General", 50_000, 10);

        var page = publicEvents.list(byOrganizer(a), 0, 20);
        assertEquals(1, page.total());
        assertEquals(pub.getSlug(), page.items().get(0).slug());
        assertEquals(50_000L, page.items().get(0).startingPriceMinor());
    }

    @Test void draftUnpublishedAndArchivedDetailPagesAre404ButCancelledIsViewable() {
        Organizer o = organizer("vis");
        Event draft = event(o, "draft", Enums.EventStatus.DRAFT, 5, "Jaipur", "Music");
        Event unpub = event(o, "unpub", Enums.EventStatus.UNPUBLISHED, 5, "Jaipur", "Music");
        Event arch = event(o, "arch", Enums.EventStatus.ARCHIVED, 5, "Jaipur", "Music");
        Event cancelled = event(o, "cx", Enums.EventStatus.CANCELLED, 5, "Jaipur", "Music");
        for (Event e : List.of(draft, unpub, arch)) {
            ApiException ex = assertThrows(ApiException.class, () -> publicEvents.getBySlug(e.getSlug()));
            assertEquals(404, ex.status().value());
        }
        assertEquals("CANCELLED", publicEvents.getBySlug(cancelled.getSlug()).salesState());
        assertEquals(404, assertThrows(ApiException.class, () -> publicEvents.getBySlug("no-such-slug")).status().value());
    }

    @Test void filtersByCityCategoryAndPriceAreAppliedOnTheServer() {
        Organizer o = organizer("flt");
        Event cheap = event(o, "cheap", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        Event dear = event(o, "dear", Enums.EventStatus.PUBLISHED, 6, "Delhi", "Comedy");
        type(cheap, "GA", 30_000, 10); type(dear, "GA", 900_000, 10);

        var jaipur = publicEvents.list(new PublicEventService.Filter(null, null, "jaipur", o.getSlug(), null, null, null, null, null), 0, 20);
        assertEquals(List.of(cheap.getSlug()), jaipur.items().stream().map(PublicEventService.EventCard::slug).toList());
        var comedy = publicEvents.list(new PublicEventService.Filter(null, "COMEDY", null, o.getSlug(), null, null, null, null, null), 0, 20);
        assertEquals(List.of(dear.getSlug()), comedy.items().stream().map(PublicEventService.EventCard::slug).toList());
        var affordable = publicEvents.list(new PublicEventService.Filter(null, null, null, o.getSlug(), null, null, null, null, 50_000L), 0, 20);
        assertEquals(1, affordable.total());
    }

    @Test void searchTreatsLikeWildcardsAsLiteralText() {
        Organizer o = organizer("wild");
        event(o, "alpha", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        var r = publicEvents.list(new PublicEventService.Filter("%", null, null, o.getSlug(), null, null, null, null, null), 0, 20);
        assertEquals(0, r.total());
    }

    @Test void paginationIsServerSide() {
        Organizer o = organizer("pg");
        for (int i = 0; i < 5; i++) event(o, "e" + i, Enums.EventStatus.PUBLISHED, 5 + i, "Jaipur", "Music");
        var p0 = publicEvents.list(byOrganizer(o), 0, 2);
        var p2 = publicEvents.list(byOrganizer(o), 2, 2);
        assertEquals(5, p0.total()); assertEquals(3, p0.totalPages());
        assertEquals(2, p0.items().size()); assertEquals(1, p2.items().size());
    }

    @Test void soldOutIsDerivedFromInventoryAndPastEventsAreNotListed() {
        Organizer o = organizer("so");
        Event e = event(o, "sold", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        TicketType t = type(e, "GA", 10_000, 1);
        reservations.reserve(t.getId(), 1);
        assertEquals("SOLD_OUT", publicEvents.getBySlug(e.getSlug()).salesState());
        event(o, "past", Enums.EventStatus.PUBLISHED, -3, "Jaipur", "Music");
        assertEquals(1, publicEvents.list(byOrganizer(o), 0, 20).total());
    }

    @Test void reservingOneEventNeverConsumesAnotherEventsInventory() {
        Organizer o = organizer("inv");
        Event a = event(o, "a", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        Event b = event(o, "b", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        TicketType ta = type(a, "GA", 10_000, 10), tb = type(b, "GA", 10_000, 10);
        reservations.reserve(ta.getId(), 4);
        assertEquals(4, types.findById(ta.getId()).orElseThrow().getReservedQuantity());
        assertEquals(0, types.findById(tb.getId()).orElseThrow().getReservedQuantity());
    }

    @Test void memberOfOneOrganizerCannotManageAnotherOrganizersEvent() {
        Organizer a = organizer("authz-a"), b = organizer("authz-b");
        Event eb = event(b, "b", Enums.EventStatus.DRAFT, 5, "Jaipur", "Music");
        type(eb, "GA", 10_000, 10);
        // Actor 999999 belongs to no organizer at all.
        ApiException ex = assertThrows(ApiException.class, () -> management.publish(eb.getPublicId(), 999_999L, "ORGANIZER"));
        assertEquals(403, ex.status().value());
        assertThrows(ApiException.class, () -> management.transition(eb.getPublicId(), EventManagementService.Transition.CANCEL, 999_999L, "EVENT_MANAGER"));
        assertEquals(Enums.EventStatus.DRAFT, events.findById(eb.getId()).orElseThrow().getStatus());
        assertNotNull(a);
    }

    @Test void stageOrderIsIndependentOfPriceAndGeneralAdmission() {
        User admin = new User();
        admin.setEmail("zone-admin-" + UUID.randomUUID() + "@test.invalid");
        admin.setPasswordHash("test-only");
        admin.setFullName("Venue Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        Long actor = users.saveAndFlush(admin).getId();
        Event e = event(organizer("zones"), "hall", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        type(e, "Standing", 10000, 10);
        for (var name : List.of("VIP", "Regular")) {
            var request = new EventManagementService.CreateTicketType(name, "", name.equals("VIP") ? 50000 : 20000,
                    50, 1, 5, null, null, 10);
            management.addTicketType(e.getPublicId(), request, actor, "ADMIN");
        }
        var passes = publicEvents.getBySlug(e.getSlug()).ticketTypes();
        assertNull(passes.get(0).stagePosition());
        assertEquals(2, passes.get(1).stagePosition());
        assertEquals(1, passes.get(2).stagePosition());
    }

    @Test void lifecycleTransitionsAreGuarded() {
        User admin = new User();
        admin.setEmail("lifecycle-admin-" + UUID.randomUUID() + "@test.invalid");
        admin.setPasswordHash("test-only");
        admin.setFullName("Lifecycle Test Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        admin = users.saveAndFlush(admin);
        Long actorId = admin.getId();

        Organizer o = organizer("life");
        Event e = event(o, "life", Enums.EventStatus.DRAFT, 5, "Jaipur", "Music");
        type(e, "GA", 10_000, 10);
        assertThrows(ApiException.class, () -> management.transition(e.getPublicId(), EventManagementService.Transition.UNPUBLISH, actorId, "ADMIN"));
        management.publish(e.getPublicId(), actorId, "ADMIN");
        assertNotNull(events.findById(e.getId()).orElseThrow().getPublishedAt());
        management.transition(e.getPublicId(), EventManagementService.Transition.UNPUBLISH, actorId, "ADMIN");
        management.transition(e.getPublicId(), EventManagementService.Transition.CANCEL, actorId, "ADMIN");
        assertEquals(Enums.EventStatus.CANCELLED, events.findById(e.getId()).orElseThrow().getStatus());
        assertThrows(ApiException.class, () -> management.publish(e.getPublicId(), actorId, "ADMIN"));
        management.transition(e.getPublicId(), EventManagementService.Transition.ARCHIVE, actorId, "ADMIN");
        assertEquals(Enums.EventStatus.ARCHIVED, events.findById(e.getId()).orElseThrow().getStatus());
    }

    @Test void duplicateSlugIsRejectedByTheDatabase() {
        Organizer o = organizer("dup");
        Event e = event(o, "dup", Enums.EventStatus.DRAFT, 5, "Jaipur", "Music");
        Event clash = new Event();
        clash.setOrganizerId(o.getId()); clash.setName("x"); clash.setSlug(e.getSlug()); clash.setStartsAt(Instant.now().plusSeconds(86_400));
        assertThrows(Exception.class, () -> events.saveAndFlush(clash));
    }

    @Test void inventoryCannotBeReducedBelowCommittedQuantity() {
        Organizer o = organizer("inv2");
        Event e = event(o, "cap", Enums.EventStatus.PUBLISHED, 5, "Jaipur", "Music");
        TicketType t = type(e, "GA", 10_000, 10);
        reservations.reserve(t.getId(), 6);
        var shrink = new EventManagementService.UpdateTicketType(null, null, null, 5, null, null, null, null, null, null, null);
        ApiException ex = assertThrows(ApiException.class, () -> management.updateTicketType(t.getPublicId(), shrink, 1L, "ADMIN"));
        assertEquals("INVENTORY_BELOW_COMMITTED", ex.code());
    }

    @Autowired private ArtistService artists;

    @Test void artistFollowsRequireConsentRespectOwnershipAndOnlyAnnouncePublishedLineupsOnce() {
        User admin = new User();
        admin.setEmail("artist-admin-"+UUID.randomUUID()+"@test.invalid");
        admin.setPasswordHash("test-only");
        admin.setFullName("Artist Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        var actor = new com.neelastack.lakhdatar.security.UserPrincipal(users.saveAndFlush(admin).getId(),admin.getEmail(),"ADMIN",true);
        var org = organizer("arts");
        var first = event(org,"first",Enums.EventStatus.DRAFT,4,"Jaipur","Music");
        type(first,"GA",10000,10);
        var other = event(organizer("other"),"other",Enums.EventStatus.PUBLISHED,5,"Delhi","Music");
        var details = new ArtistService.Details("Studio Trio","Jazz","Live music",null);
        var id = artists.save(first.getPublicId(),null,details,actor);
        assertThrows(ApiException.class,()->artists.profile(id));
        assertThrows(ApiException.class,()->artists.change(other.getPublicId(),id,true,actor));
        assertThrows(ApiException.class,()->artists.save(other.getPublicId(),id,details,actor));
        management.publish(first.getPublicId(),actor.userId(),"ADMIN");
        assertEquals(first.getSlug(),artists.profile(id).shows().getFirst().slug());
        var sent = new java.util.ArrayList<ArtistFollowService.Delivery>();
        var mail = new TicketAlertMailer(null) {
            boolean fail = true;
            @Override boolean enabled() { return true; }
            @Override void sendArtist(ArtistFollowService.Delivery msg) {
                if (msg.slug()!=null && fail) {
                    fail=false;
                    throw new org.springframework.mail.MailSendException("test");
                }
                sent.add(msg);
            }
        };
        var follows = new ArtistFollowService(jdbc,artists,rateLimits,mail);
        String client = UUID.randomUUID().toString();
        follows.join(id,"Fan@example.org",client);
        follows.join(id,"fan@example.org",client);
        follows.processBatch();
        assertEquals(1,sent.size());
        assertNull(sent.getFirst().slug());
        assertEquals(0,artists.options(first.getPublicId(),actor).getFirst().followers());
        var token = sent.getFirst().token();
        follows.manage(token,true);
        assertEquals(1,artists.options(first.getPublicId(),actor).getFirst().followers());
        var next = event(org,"second",Enums.EventStatus.DRAFT,6,"Delhi","Music");
        type(next,"GA",10000,10);
        artists.change(next.getPublicId(),id,true,actor);
        assertEquals(1,artists.profile(id).shows().size());
        management.publish(next.getPublicId(),actor.userId(),"ADMIN");
        follows.processBatch();
        assertEquals(1,sent.size());
        artists.change(next.getPublicId(),id,false,actor);
        jdbc.update("update artist_messages set next_attempt=now() where event_id=?",next.getId());
        follows.processBatch();
        assertEquals(1,sent.size());
        artists.change(next.getPublicId(),id,true,actor);
        follows.processBatch();
        follows.processBatch();
        assertEquals(2,sent.size());
        assertEquals(next.getSlug(),sent.getLast().slug());
        var last = event(org,"third",Enums.EventStatus.PUBLISHED,7,"Delhi","Music");
        artists.change(last.getPublicId(),id,true,actor);
        follows.manage(token,false);
        follows.processBatch();
        assertEquals(2,sent.size());
        assertThrows(ApiException.class,()->follows.manage(token,true));
        follows.stop();
    }

    @Autowired private GroupBookingService groups;

    private OrderService.CheckoutRequest groupRequest(Event e,TicketType t,int quantity) {
        String key=UUID.randomUUID().toString();
        return new OrderService.CheckoutRequest(e.getPublicId(),"Buyer",key+"@example.org","9876543210",
                key,List.of(new OrderService.CheckoutItem(t.getPublicId(),quantity,null)),key,null,10000L*quantity);
    }

    @Test void groupSpotsProtectInventoryAndSettleIndependently() {
        var e=event(organizer("groups"),"concert",Enums.EventStatus.PUBLISHED,4,"Jaipur","Music");
        var t=type(e,"GA",10000,12);
        var other=type(e,"Other",10000,12);
        var plan=groups.create(e.getPublicId(),t.getPublicId(),3,UUID.randomUUID().toString());
        var one=new GroupBookingService.Share(plan.invite(),1);
        var two=new GroupBookingService.Share(plan.invite(),2);
        assertEquals(List.of("OPEN","OPEN","OPEN"),plan.spots());
        assertEquals(0,types.findById(t.getId()).orElseThrow().getReservedQuantity());
        assertThrows(ApiException.class,()->checkout.checkout(groupRequest(e,other,1),one));
        assertEquals(0,types.findById(other.getId()).orElseThrow().getReservedQuantity());
        assertThrows(ApiException.class,()->checkout.checkout(groupRequest(e,t,2),one));
        var buyer=groupRequest(e,t,1);
        var first=checkout.checkout(buyer,one);
        assertEquals(first.orderNumber(),checkout.checkout(buyer,one).orderNumber());
        assertThrows(ApiException.class,()->checkout.checkout(buyer,two));
        assertThrows(ApiException.class,()->checkout.checkout(groupRequest(e,t,1),one));
        assertEquals(1,types.findById(t.getId()).orElseThrow().getReservedQuantity());
        var second=checkout.checkout(groupRequest(e,t,1),two);
        assertNotEquals(first.orderNumber(),second.orderNumber());
        var payment=payments.findByProviderOrderId(first.providerOrderId()).orElseThrow();
        var captured=new PaymentGatewayProvider.ProviderPayment("test-"+UUID.randomUUID(),
                first.providerOrderId(),10000L,"INR","captured",null,0,null,true);
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(payment.getId(),captured).status());
        assertEquals(List.of("CONFIRMED","PENDING","OPEN"),groups.view(plan.invite()).spots());
        assertThrows(ApiException.class,()->checkout.checkout(groupRequest(e,t,1),one));
        jdbc.update("update group_booking_spots set expires_at=now()-interval '1 minute' where invite=?",plan.invite());
        assertThrows(ApiException.class,()->groups.view(plan.invite()));
        assertThrows(ApiException.class,()->checkout.checkout(groupRequest(e,t,1),new GroupBookingService.Share(plan.invite(),3)));
        assertEquals(1,types.findById(t.getId()).orElseThrow().getReservedQuantity());
    }

    @Test void competingBuyersCanOnlyStartOneCheckoutForTheSameSpot() throws Exception {
        var e=event(organizer("race"),"concert",Enums.EventStatus.PUBLISHED,4,"Jaipur","Music");
        var t=type(e,"Floor",10000,12);
        var plan=groups.create(e.getPublicId(),t.getPublicId(),2,UUID.randomUUID().toString());
        var share=new GroupBookingService.Share(plan.invite(),1);
        var start=new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<String> buy=()->{
            start.await(10,java.util.concurrent.TimeUnit.SECONDS);
            try { checkout.checkout(groupRequest(e,t,1),share); return "OK"; }
            catch(ApiException ex) { return ex.code(); }
        };
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a=pool.submit(buy);
            var b=pool.submit(buy);
            assertEquals(java.util.Set.of("OK","GROUP_UNAVAILABLE"),java.util.Set.of(a.get(),b.get()));
        }
        assertEquals(1,types.findById(t.getId()).orElseThrow().getReservedQuantity());
    }

    @Autowired private SettlementService settlements;
    @Autowired private FinanceService finance;

    @Test void settlementScopesRefundsAndRecordsOnlyOneReviewedTransfer() {
        var admin=new User();
        admin.setEmail(UUID.randomUUID()+"@example.org");
        admin.setPasswordHash("test-only");
        admin.setFullName("Settlement Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        var uid=users.saveAndFlush(admin).getId();
        var actor=new com.neelastack.lakhdatar.security.UserPrincipal(uid,admin.getEmail(),"ADMIN",true);
        var member=new com.neelastack.lakhdatar.security.UserPrincipal(uid,admin.getEmail(),"FINANCE",true);
        var org=organizer("settlements");
        var e=event(org,"show",Enums.EventStatus.PUBLISHED,4,"Jaipur","Music");
        event(organizer("separate"),"unrelated",Enums.EventStatus.PUBLISHED,4,"Delhi","Comedy");
        var t=type(e,"Floor",10000,10);
        assertTrue(settlements.report(member).items().isEmpty());
        jdbc.update("insert into organizer_members(organizer_id,user_id,role) values(?,?,'FINANCE')",org.getId(),uid);
        assertEquals(1,settlements.report(member).items().size());
        assertFalse(settlements.report(member).canManage());
        var id=e.getPublicId();
        var rate=new SettlementService.Rate(750,null);
        assertThrows(ApiException.class,()->settlements.rate(member,id,rate));
        var pending=checkout.checkout(groupRequest(e,t,1));
        var payment=payments.findByProviderOrderId(pending.providerOrderId()).orElseThrow();
        var captured=new PaymentGatewayProvider.ProviderPayment("test-"+UUID.randomUUID(),
                pending.providerOrderId(),10000L,"INR","captured",null,0,null,true);
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(payment.getId(),captured).status());
        assertEquals("RATE_REQUIRED",settlements.report(member).items().getFirst().status());
        settlements.rate(actor,id,rate);
        assertThrows(ApiException.class,()->settlements.rate(actor,id,rate));
        assertEquals("PENDING",settlements.report(member).items().getFirst().status());
        jdbc.update("update events set status='COMPLETED', starts_at=now()-interval '1 day' where id=?",e.getId());
        jdbc.update("insert into refunds(payment_id,amount_minor,status) values(?,2000,'PROCESSING')",payment.getId());
        assertEquals("PENDING",settlements.report(member).items().getFirst().status());
        jdbc.update("update refunds set status='COMPLETED' where payment_id=?",payment.getId());
        var ready=settlements.report(member).items().getFirst();
        assertEquals("READY",ready.status());
        assertEquals(600L,ready.commissionMinor());
        assertEquals(7400L,ready.payableMinor());
        var receipt=new SettlementService.Receipt("bank-"+UUID.randomUUID(),7400,750,10000,2000);
        assertThrows(ApiException.class,()->settlements.record(member,id,receipt));
        assertThrows(ApiException.class,()->settlements.record(actor,id,new SettlementService.Receipt("BAD123",7401,750,10000,2000)));
        settlements.record(actor,id,receipt);
        assertEquals("PAID",settlements.report(member).items().getFirst().status());
        var other=event(organizer("payout"),"second",Enums.EventStatus.PUBLISHED,6,"Delhi","Music");
        var otherTier=type(other,"GA",10000,10);
        var otherOrder=checkout.checkout(groupRequest(other,otherTier,1));
        var otherPayment=payments.findByProviderOrderId(otherOrder.providerOrderId()).orElseThrow();
        checkout.reconcileCapturedPayment(otherPayment.getId(),new PaymentGatewayProvider.ProviderPayment(
                "test-"+UUID.randomUUID(),otherOrder.providerOrderId(),10000L,"INR","captured",null,0,null,true));
        settlements.rate(actor,other.getPublicId(),new SettlementService.Rate(0,null));
        jdbc.update("update events set status='COMPLETED', starts_at=now()-interval '1 day' where id=?",other.getId());
        var reused=new SettlementService.Receipt(receipt.reference(),10000,0,10000,0);
        assertEquals("DUPLICATE_PAYOUT",assertThrows(ApiException.class,()->
                settlements.record(actor,other.getPublicId(),reused)).code());
        assertThrows(ApiException.class,()->settlements.record(actor,id,receipt));
        assertThrows(ApiException.class,()->settlements.rate(actor,id,new SettlementService.Rate(0,750)));
        jdbc.update("insert into refunds(payment_id,amount_minor,status) values(?,8000,'PROCESSING')",payment.getId());
        jdbc.update("update refunds set status='COMPLETED' where payment_id=? and status='PROCESSING'",payment.getId());
        jdbc.update("update payments set status='REFUNDED' where id=?",payment.getId());
        var late=settlements.report(member).items().getFirst();
        assertEquals("ADJUSTMENT",late.status());
        assertEquals(-7400L,late.balanceMinor());
        assertEquals(10000L,finance.overview(member).grossCapturedMinor());
        assertEquals(0L,finance.overview(member).netMinor());
        jdbc.update("update refunds set amount_minor=7999 where payment_id=? and amount_minor=8000",payment.getId());
        assertEquals("REVIEW",settlements.report(member).items().getFirst().status());
    }

    @Autowired private DemandPricingService pricing;

    @Test void demandPricesUseCommittedInventoryAndPreserveExistingHolds() {
        var admin=new User();
        admin.setEmail(UUID.randomUUID()+"@example.org");
        admin.setPasswordHash("test-only");
        admin.setFullName("Pricing Admin");
        admin.setRole(Enums.UserRole.ADMIN);
        var actor=new com.neelastack.lakhdatar.security.UserPrincipal(users.saveAndFlush(admin).getId(),admin.getEmail(),"ADMIN");
        var outsider=new com.neelastack.lakhdatar.security.UserPrincipal(actor.userId(),actor.email(),"ORGANIZER");
        var org=organizer("tiers");
        var e=event(org,"concert",Enums.EventStatus.PUBLISHED,5,"Jaipur","Music");
        var t=type(e,"Floor",10000,4);
        var id=e.getPublicId();
        var section=t.getPublicId();
        var rule=new DemandPricingService.Rule(25,12000,50,15000);
        var change=new DemandPricingService.Change(10000,null,true,rule);
        assertThrows(ApiException.class,()->pricing.save(id,section,change,outsider));
        assertThrows(ApiException.class,()->pricing.save(id,section,
                new DemandPricingService.Change(10000,null,true,new DemandPricingService.Rule(80,13000,50,14000)),actor));
        pricing.save(id,section,change,actor);
        assertEquals("STALE_RULE",assertThrows(ApiException.class,()->pricing.save(id,section,change,actor)).code());
        var first=groupRequest(e,t,1);
        var held=checkout.checkout(first);
        assertEquals(10000L,publicEvents.getBySlug(e.getSlug()).startingPriceMinor());
        var other=checkout.checkout(groupRequest(e,t,1));
        var payment=payments.findByProviderOrderId(other.providerOrderId()).orElseThrow();
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(payment.getId(),
                new PaymentGatewayProvider.ProviderPayment("test-"+UUID.randomUUID(),other.providerOrderId(),
                        10000L,"INR","captured",null,0,null,true)).status());
        assertEquals(12000L,publicEvents.getBySlug(e.getSlug()).startingPriceMinor());
        var filter=new PublicEventService.Filter(null,null,null,org.getSlug(),null,null,null,12000L,12000L);
        assertEquals(12000L,publicEvents.list(filter,0,10).items().getFirst().startingPriceMinor());
        assertEquals("PRICE_CHANGED",assertThrows(ApiException.class,()->checkout.checkout(groupRequest(e,t,1))).code());
        assertEquals(1,types.findById(t.getId()).orElseThrow().getReservedQuantity());
        assertEquals(held.orderNumber(),checkout.checkout(first).orderNumber());
        var original=payments.findByProviderOrderId(held.providerOrderId()).orElseThrow();
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(original.getId(),
                new PaymentGatewayProvider.ProviderPayment("test-"+UUID.randomUUID(),held.providerOrderId(),
                        10000L,"INR","captured",null,0,null,true)).status());
        assertEquals(0,publicEvents.list(filter,0,10).total());
        var report=pricing.read(id,section,actor);
        assertEquals(15000L,report.currentMinor());
        assertEquals(3,report.history().size());
        assertEquals("INVENTORY",report.history().getFirst().reason());
        assertEquals(20000L,report.sales().getFirst().revenueMinor());
        management.setOffer(id,new EventOffer("SAVE10",10,0,Instant.now().plusSeconds(3600)),actor.userId(),"ADMIN");
        assertEquals(13500L,checkout.quoteOffer(id,"SAVE10",first.items(),UUID.randomUUID().toString()).payableMinor());
        jdbc.update("update ticket_types set early_price_minor=8000,early_ends_at=now()+interval '1 hour' where id=?",t.getId());
        var pass=publicEvents.getBySlug(e.getSlug()).ticketTypes().getFirst();
        assertEquals(8000L,pass.priceMinorUnits());
        assertEquals(15000L,pass.regularPriceMinor());
        pricing.save(id,section,new DemandPricingService.Change(10000,rule,false,null),actor);
        assertEquals("DISABLED",pricing.read(id,section,actor).history().getFirst().reason());
        assertEquals(10000L,publicEvents.getBySlug(e.getSlug()).ticketTypes().getFirst().regularPriceMinor());
    }

    @Autowired private RefundService refundService;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean(name = "integrationRazorpayGateway")
    private PaymentGatewayProvider testRazorpay;

    @Test void rejectedRefundBlocksAllAutomaticRequeuesUntilVerifiedSettlement() {
        var event = event(organizer("blocked"), "live", Enums.EventStatus.PUBLISHED, 4, "Jaipur", "Music");
        var started = checkout.checkout(groupRequest(event, type(event,"GA",10000,10), 1));
        var payment = payments.findByProviderOrderId(started.providerOrderId()).orElseThrow();
        var capture = new PaymentGatewayProvider.ProviderPayment("test-" + UUID.randomUUID(),
                started.providerOrderId(), 10000, "INR", "captured", null, 0, null, true);
        assertEquals("FULFILLED", checkout.reconcileCapturedPayment(payment.getId(), capture).status());
        org.mockito.Mockito.doReturn(List.of(capture)).when(testRazorpay).fetchPaymentsForOrder(capture.orderId());
        org.mockito.Mockito.doThrow(new RazorpayService.RefundRejected(RazorpayService.Rejection.RZP_LOW_BALANCE))
                .when(testRazorpay).refund(org.mockito.ArgumentMatchers.eq(capture.id()), org.mockito.ArgumentMatchers.eq(capture.orderId()),
                        org.mockito.ArgumentMatchers.eq(10000L), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());

        var first = refundService.queueCapturedPaymentRefund(payment.getId(), "sandbox test");
        assertNotNull(first);
        assertEquals("RZP_LOW_BALANCE", jdbc.queryForObject(
                "select provider_status from refunds where id=? and status='FAILED' and manual_review_required",
                String.class, first.refundId()));
        jdbc.update("update events set status='CANCELLED' where id=?",event.getId());
        assertTrue(payments.findUnqueuedPendingRefunds(Instant.now().plusSeconds(60)).stream()
                .noneMatch(p -> p.getId().equals(payment.getId())));
        assertTrue(payments.findCancelledEventRefundCandidates("CANCELLED", List.of("REFUND_PENDING"), 8,
                org.springframework.data.domain.PageRequest.of(0,100)).stream()
                .noneMatch(p -> p.getId().equals(payment.getId())));
        assertNull(refundService.queueCapturedPaymentRefundOnly(payment.getId(), "Event cancellation"));
        assertNull(refundService.queueCapturedPaymentRefund(payment.getId(), "late capture"));
        refundService.processRefund(first.refundId());
        assertEquals(1, jdbc.queryForObject("select count(*) from refunds where payment_id=?", Integer.class, payment.getId()));
        assertEquals(10000L, jdbc.queryForObject("select sum(amount_minor) from financial_ledger_entries where payment_id=?",
                Long.class, payment.getId()));

        String providerId = "test-" + UUID.randomUUID();
        for (int i = 0; i < 2; i++) refundService.reconcileProviderRefund(payment.getId(), providerId, "processed", 10000);
        assertEquals(0, jdbc.queryForObject("select count(*) from refunds where payment_id=? and manual_review_required",
                Integer.class, payment.getId()));
        assertEquals(0L, jdbc.queryForObject("select sum(amount_minor) from financial_ledger_entries where payment_id=?",
                Long.class, payment.getId()));
        assertEquals(Enums.PaymentStatus.REFUNDED, payments.findById(payment.getId()).orElseThrow().getStatus());
    }

    @Test void directProviderRefundsAreFinalAndAppearExactlyOnceInTheLedger() {
        var e=event(organizer("refunds"),"live",Enums.EventStatus.PUBLISHED,4,"Jaipur","Music");
        var t=type(e,"GA",10000,10);
        var started=checkout.checkout(groupRequest(e,t,1));
        var payment=payments.findByProviderOrderId(started.providerOrderId()).orElseThrow();
        assertEquals("FULFILLED",checkout.reconcileCapturedPayment(payment.getId(),
                new PaymentGatewayProvider.ProviderPayment("test-"+UUID.randomUUID(),started.providerOrderId(),
                    10000L,"INR","captured",null,0,null,true)).status());
        String ref="test-"+UUID.randomUUID();
        for (String state:List.of("SUCCESS","PENDING","FAILED","SUCCESS"))
            refundService.reconcileProviderRefund(payment.getId(),ref,state,2500);
        assertEquals("COMPLETED",jdbc.queryForObject("select status from refunds where provider_refund_id=?",String.class,ref));
        assertEquals("REFUND_EVENT_MISMATCH",assertThrows(ApiException.class,()->
                refundService.reconcileProviderRefund(payment.getId(),ref,"SUCCESS",2400)).code());
        assertEquals(7500L,jdbc.queryForObject("select sum(amount_minor) from financial_ledger_entries where payment_id=?",Long.class,payment.getId()));
        assertEquals(Enums.OrderStatus.CONFIRMED,orders.findById(payment.getOrderId()).orElseThrow().getStatus());
        assertEquals("REFUND_TOTAL_EXCEEDS_PAYMENT",assertThrows(ApiException.class,()->
                refundService.reconcileProviderRefund(payment.getId(),"test-"+UUID.randomUUID(),"SUCCESS",7501)).code());
        String last="test-"+UUID.randomUUID();
        refundService.reconcileProviderRefund(payment.getId(),last,"processed",7500);
        refundService.reconcileProviderRefund(payment.getId(),last,"pending",7500);
        assertEquals(Enums.PaymentStatus.REFUNDED,payments.findById(payment.getId()).orElseThrow().getStatus());
        assertEquals(Enums.TicketStatus.REFUNDED,tickets.findByOrderIdOrderByTicketNumberAsc(payment.getOrderId()).getFirst().getStatus());
        assertEquals(3,jdbc.queryForObject("select count(*) from financial_ledger_entries where payment_id=?",Integer.class,payment.getId()));
        assertEquals(0L,jdbc.queryForObject("select sum(amount_minor) from financial_ledger_entries where payment_id=?",Long.class,payment.getId()));
        assertEquals(0L,jdbc.queryForObject("select discrepancies from event_payment_reconciliation where event_id=?",Long.class,e.getId()));
    }

    @Autowired private CheckInService scanner;

    @Test void concurrentCheckoutsAndCaptureRetriesRespectCapacity() throws Exception {
        var e = event(organizer("rush"), "rush", Enums.EventStatus.PUBLISHED, 4, "Jaipur", "Music");
        var t = type(e, "Floor", 10000, 4);
        var start = new java.util.concurrent.CountDownLatch(1);
        var successful = new java.util.ArrayList<String>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var ordersStarted = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 24; i++) {
                ordersStarted.add(pool.submit(() -> {
                    start.await();
                    try {
                        return checkout.checkout(groupRequest(e, t, 1)).providerOrderId();
                    } catch (ApiException ex) {
                        assertEquals("SOLD_OUT", ex.code());
                        return null;
                    }
                }));
            }
            start.countDown();
            for (var attempt : ordersStarted) {
                String id = attempt.get(30, java.util.concurrent.TimeUnit.SECONDS);
                if (id != null) successful.add(id);
            }
            assertEquals(4, new java.util.HashSet<>(successful).size());
            assertEquals(4, successful.size());
            assertEquals(4, types.findById(t.getId()).orElseThrow().getReservedQuantity());

            var callbacks = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (String id : successful) {
                var payment = payments.findByProviderOrderId(id).orElseThrow();
                var capture = new PaymentGatewayProvider.ProviderPayment("test-" + UUID.randomUUID(),
                        id, 10000L, "INR", "captured", null, 0, null, true);
                for (int copy = 0; copy < 3; copy++) {
                    callbacks.add(pool.submit(() -> checkout.reconcileCapturedPayment(payment.getId(), capture).status()));
                }
            }
            for (var callback : callbacks)
                assertEquals("FULFILLED", callback.get(30, java.util.concurrent.TimeUnit.SECONDS));
        }
        var inventory = types.findById(t.getId()).orElseThrow();
        assertEquals(0, inventory.getReservedQuantity());
        assertEquals(4, inventory.getSoldQuantity());
        assertEquals(4, tickets.countByEventId(e.getId()));
        assertEquals(40000L, jdbc.queryForObject("select sum(amount_minor) from financial_ledger_entries where event_id=?",
                Long.class, e.getId()));
    }

    @Test void refundedGroupCannotEnterAndScannerPreservesTicketPosition() {
        var e = event(organizer("gate"), "gate", Enums.EventStatus.PUBLISHED, 4, "Jaipur", "Music");
        var t = type(e, "Floor", 10000, 5);
        var started = checkout.checkout(groupRequest(e, t, 3));
        var payment = payments.findByProviderOrderId(started.providerOrderId()).orElseThrow();
        var capture = new PaymentGatewayProvider.ProviderPayment("test-" + UUID.randomUUID(),
                started.providerOrderId(), 30000L, "INR", "captured", null, 0, null, true);
        assertEquals("FULFILLED", checkout.reconcileCapturedPayment(payment.getId(), capture).status());
        var passes = tickets.findByOrderIdOrderByTicketNumberAsc(payment.getOrderId());
        assertEquals(3, passes.size());
        refundService.reconcileProviderRefund(payment.getId(), "test-" + UUID.randomUUID(), "SUCCESS", 30000);
        assertEquals("REFUNDED", checkout.reconcileCapturedPayment(payment.getId(), capture).status());
        e.setStartsAt(Instant.now().minusSeconds(60));
        events.saveAndFlush(e);
        var admin = new User();
        admin.setFullName("Gate Admin");
        admin.setEmail(UUID.randomUUID() + "@example.org");
        admin.setPasswordHash("test-only");
        admin.setRole(Enums.UserRole.ADMIN);
        var uid = users.saveAndFlush(admin).getId();
        String credential = qr.credentialFor(passes.getFirst().getPublicId());
        var other = event(organizer("wronggate"), "other", Enums.EventStatus.PUBLISHED, 0, "Jaipur", "Music");
        var wrong = scanner.scan(new CheckInService.ScanRequest(credential, other.getPublicId(), uid,
                "ADMIN", "North", UUID.randomUUID().toString()));
        var invalid = scanner.scan(new CheckInService.ScanRequest(credential + "x", e.getPublicId(), uid,
                "ADMIN", "North", UUID.randomUUID().toString()));
        assertEquals(Enums.CheckInResult.WRONG_EVENT, wrong.result());
        assertEquals(Enums.CheckInResult.INVALID, invalid.result());
        for (var result : List.of(wrong, invalid)) {
            assertNull(result.ticket());
            assertNull(result.ticketType());
            assertNull(result.issuedByName());
            assertNull(result.ticketSource());
            assertEquals(0, result.ticketPosition());
            assertEquals(0, result.orderTicketCount());
        }
        for (int i = 0; i < passes.size(); i++) {
            var scan = scanner.scan(new CheckInService.ScanRequest(qr.credentialFor(passes.get(i).getPublicId()),
                    e.getPublicId(), uid, "ADMIN", "North", UUID.randomUUID().toString()));
            assertEquals(Enums.CheckInResult.REFUNDED, scan.result());
            assertEquals("Floor", scan.ticketType());
            assertEquals(3, scan.orderTicketCount());
            assertEquals(i + 1, scan.ticketPosition());
        }
        assertEquals(0, tickets.countByEventIdAndStatus(e.getId(), Enums.TicketStatus.CHECKED_IN));
    }

    @Test void cashfreeRequiresPhoneBeforeHoldingInventory() {
        var e = event(organizer("phone"), "music", Enums.EventStatus.PUBLISHED, 4, "Jaipur", "Music");
        e.setPaymentProvider(Enums.PaymentProvider.CASHFREE);
        events.saveAndFlush(e);
        var t = type(e, "Floor", 10000, 1);
        var sample = groupRequest(e, t, 1);
        var request = new OrderService.CheckoutRequest(e.getPublicId(), sample.customerName(), sample.customerEmail(),
                null, sample.idempotencyKey(), sample.items(), "phone-test", null, 10000L);
        assertEquals("INVALID_CUSTOMER_PHONE", assertThrows(ApiException.class, () -> checkout.checkout(request)).code());
        assertTrue(orders.findByIdempotencyKey(sample.idempotencyKey()).isEmpty());
        assertEquals(0, types.findById(t.getId()).orElseThrow().getReservedQuantity());
    }

    @Autowired private DistributedLockService paymentLocks;

    @Test void failedRetryPreservesSessionAndFourConcurrentRetriesReuseTheOrder() throws Exception {
        var e = event(organizer("retry"), "music", Enums.EventStatus.PUBLISHED, 4, "Jaipur", "Music");
        var t = type(e, "Floor", 10000, 2);
        var request = groupRequest(e, t, 1);
        var initial = checkout.checkout(request);
        var order = orders.findByIdempotencyKey(request.idempotencyKey()).orElseThrow();
        try (var lock = paymentLocks.tryAcquire("payment-order:" + order.getId(), java.time.Duration.ofSeconds(10))) {
            assertTrue(lock.acquired());
            assertEquals("CHECKOUT_BUSY", assertThrows(ApiException.class, () -> checkout.checkout(request)).code());
            assertEquals(order.getCheckoutSessionHash(), orders.findById(order.getId()).orElseThrow().getCheckoutSessionHash());
        }
        // Use a separate customer so the intentional contention above does not consume this burst's quota.
        var buyer = groupRequest(e, t, 1);
        var seed = checkout.checkout(buyer);
        var start = new java.util.concurrent.CyclicBarrier(4);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var retries = new java.util.ArrayList<java.util.concurrent.Future<OrderService.CheckoutResponse>>();
            for (int i = 0; i < 4; i++) {
                retries.add(pool.submit(() -> {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return checkout.checkout(buyer);
                }));
            }
            for (var future : retries) {
                var result = future.get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(seed.orderPublicId(), result.orderPublicId());
                assertEquals(seed.providerOrderId(), result.providerOrderId());
            }
        }
        assertNotEquals(initial.orderPublicId(), seed.orderPublicId());
        assertEquals(2, types.findById(t.getId()).orElseThrow().getReservedQuantity());
    }
}
