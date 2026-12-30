package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.config.EnterpriseLog;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.neelastack.lakhdatar.config.AppProperties;
import com.neelastack.lakhdatar.domain.*;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.*;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

@Service
@RequiredArgsConstructor
public class OrderService {
    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    private final EventRepository events; private final TicketTypeRepository ticketTypes; private final OrderRepository orders; private final OrderItemRepository items;
    private final PaymentRepository payments; private final PaymentAttemptRepository paymentAttempts; private final TicketRepository tickets; private final TicketReservationRepository reservations; private final TicketReservationService reservationService;
    private final TicketMailService ticketMail; private final PaymentGatewayRouter gateways; private final QrCredentialService qr; private final AccessTokenService accessTokens; private final AuditService audit; private final AppProperties props;
    private final JdbcTemplate jdbc; private final RateLimitService rateLimits; private final TransactionTemplate tx; private final DistributedLockService locks; private final RefundService refundService; private final PaymentStateMachine paymentStateMachine;
    private final SecureRandom secureRandom = new SecureRandom();
    @org.springframework.beans.factory.annotation.Value("${app.payment.reconciliation-window-hours:168}") private long recoveryWindowHours = 168;
    @org.springframework.beans.factory.annotation.Value("${app.payment.recovery-recheck-ms:30000}") private long recoveryRecheckMs = 30_000;
    @org.springframework.beans.factory.annotation.Value("${app.worker.enabled:true}") private boolean workerEnabled = true;

    public record CheckoutItem(UUID ticketTypeId,int quantity,List<String> seats){}
    public record CheckoutRequest(UUID eventId,String customerName,String customerEmail,String customerPhone,String idempotencyKey,List<CheckoutItem> items,String clientKey,String offerCode,Long expectedTotalMinor){
        public CheckoutRequest(UUID eventId,String name,String email,String phone,String key,List<CheckoutItem> items,String client) {
            this(eventId,name,email,phone,key,items,client,null,null);
        }
    }
    public record CheckoutResponse(String orderPublicId,String orderNumber,String provider,String providerOrderId,String providerPublicKey,String providerSessionId,
            long amountMinorUnits,String currency,Instant reservationExpiresAt,String providerCheckoutMode,
            @JsonIgnore String checkoutSessionToken,long checkoutSessionTtlSeconds){}
    public record VerifyRequest(String providerOrderId,String providerPaymentId,String providerSignature,String checkoutSessionToken,String clientKey){
        public VerifyRequest(String providerOrderId,String providerPaymentId,String providerSignature,String checkoutSessionToken){
            this(providerOrderId,providerPaymentId,providerSignature,checkoutSessionToken,"unknown");
        }
    }
    public record TicketRef(UUID ticketId,String ticketNumber,String accessToken){}
    public record VerifyResponse(String orderPublicId,String orderNumber,String status,List<TicketRef> tickets,String transactionId){}
    public record CaptureReconciliation(String orderNumber,String status){}

    public EventOffer.Quote quoteOffer(UUID eventId,String code,List<CheckoutItem> lines,String client) {
        if (!rateLimits.allow("offer:"+client,props.rateLimit().publicCheckoutPerWindow(),Duration.ofSeconds(props.rateLimit().windowSeconds())))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"RATE_LIMITED","Too many offer attempts.");
        Event event = events.findByPublicId(eventId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,"EVENT_NOT_FOUND","Event not found"));
        String block = bookingBlockCode(event,Instant.now());
        if (block != null) throw new ApiException(HttpStatus.CONFLICT,block,bookingBlockMessage(block));
        Map<UUID,Integer> counts = new HashMap<>();
        List<TicketType> types = new ArrayList<>();
        long quantity = 0;
        for (CheckoutItem item : lines) {
            quantity += item.quantity();
            if (item.quantity() < 1 || quantity > props.checkout().maxTicketsPerOrder() ||
                    counts.putIfAbsent(item.ticketTypeId(),item.quantity()) != null)
                throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_CART","Check your ticket quantities.");
            TicketType type = ticketTypes.findByPublicId(item.ticketTypeId()).filter(t -> event.getId().equals(t.getEventId()))
                    .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST,"INVALID_CART","Check your ticket selection."));
            validateTicketType(type,item.quantity());
            types.add(type);
        }
        return EventOffer.quote(EventOffer.read(jdbc,event.getId()),code,types,counts);
    }

    public CheckoutResponse checkout(CheckoutRequest request){ return checkout(request,null); }

    public CheckoutResponse checkout(CheckoutRequest request,GroupBookingService.Share group){
        long started = System.nanoTime();
        java.time.Duration checkoutWindow=java.time.Duration.ofSeconds(props.rateLimit().windowSeconds());
        String client = request.clientKey()==null?"unknown":request.clientKey();
        String checkoutEmailKey = request.customerEmail()==null?"unknown":hashForRateLimit(request.customerEmail().trim().toLowerCase(java.util.Locale.ROOT));
        if(!rateLimits.allow("checkout:"+client,props.rateLimit().publicCheckoutPerWindow(),checkoutWindow)
                || !rateLimits.allow("checkout-email:"+checkoutEmailKey,Math.max(5,props.rateLimit().publicCheckoutPerWindow()/2),checkoutWindow))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"RATE_LIMITED","Too many checkout attempts");
        validateText(request.customerName(),"Customer name"); validateEmail(request.customerEmail()); validatePhone(request.customerPhone());
        if(request.idempotencyKey()==null||!request.idempotencyKey().matches("[A-Za-z0-9_-]{16,100}")) throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_IDEMPOTENCY_KEY","Invalid idempotency key");

        LocalCheckout local = tx.execute(status -> createLocalCheckout(request,group));
        if (local == null) throw new ApiException(HttpStatus.CONFLICT,"CHECKOUT_INITIALIZATION_FAILED","Checkout could not be initialized");
        CheckoutResponse response = provisionPaymentOrder(local.orderId(), local.checkoutSessionToken(), local.retry());
        EnterpriseLog.info(log, "order.checkout.initialized", "event.category", "order", "order.id", local.orderId(), "payment.provider", response.provider(), "payment.amount_minor", response.amountMinorUnits(), "cart.item_count", request.items()==null?0:request.items().size(), "duration.ms", (System.nanoTime()-started)/1_000_000L);
        return response;
    }

    private LocalCheckout createLocalCheckout(CheckoutRequest request,GroupBookingService.Share group){
        lockIdempotency(request.idempotencyKey());
        Optional<Order> existing=orders.findByIdempotencyKey(request.idempotencyKey());
        if(existing.isPresent()) {
            Order o=existing.get();
            GroupBookingService.checkRetry(jdbc,group,o.getId());
            if(!sameCheckoutRequest(o, request))
                throw new ApiException(HttpStatus.CONFLICT,"IDEMPOTENCY_CONFLICT","This idempotency key is already associated with a different checkout");
            if(o.getStatus()==Enums.OrderStatus.CONFIRMED) throw new ApiException(HttpStatus.CONFLICT,"ORDER_ALREADY_CONFIRMED","Order is already confirmed");
            if(o.getStatus()!=Enums.OrderStatus.AWAITING_PAYMENT && o.getStatus()!=Enums.OrderStatus.CREATED)
                throw new ApiException(HttpStatus.CONFLICT,"ORDER_CLOSED","This order can no longer be paid. Start a new checkout.");
            payments.findByOrderId(o.getId()).orElseThrow(()->new ApiException(HttpStatus.CONFLICT,"ORDER_INCOMPLETE","Order is still initializing; retry shortly"));
            if(o.getEventId()!=null){
                Event existingEvent=events.findByIdForUpdate(o.getEventId()).orElseThrow();
                Instant now = Instant.now();
                String bookingBlock = bookingBlockCode(existingEvent, now);
                if (bookingBlock != null)
                    throw new ApiException(HttpStatus.CONFLICT, bookingBlock, bookingBlockMessage(bookingBlock));
            }
            if(!reservations.findByOrderIdOrderByIdAsc(o.getId()).stream().allMatch(r->r.getStatus()==Enums.ReservationStatus.HELD && r.getExpiresAt().isAfter(Instant.now())))
                throw new ApiException(HttpStatus.CONFLICT,"RESERVATION_EXPIRED","The ticket reservation for this order has expired. Start a new checkout.");
            String checkoutSessionToken = newCheckoutSessionToken();
            // Preserve the working session until this retry has a usable provider order.
            EnterpriseLog.info(log, "order.checkout.idempotent_reuse", "event.category", "order", "order.id", o.getId(), "order.number", o.getOrderNumber());
            return new LocalCheckout(o.getId(), checkoutSessionToken, true);
        }
        Event event=events.findByPublicId(request.eventId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"EVENT_NOT_FOUND","Event not found"));
        Instant now = Instant.now();
        String bookingBlock = bookingBlockCode(event, now);
        if (bookingBlock != null)
            throw new ApiException(HttpStatus.CONFLICT, bookingBlock, bookingBlockMessage(bookingBlock));

        // Reject unusable Cashfree contact details before creating a hold or a payment.
        if (event.getPaymentProvider() == Enums.PaymentProvider.CASHFREE)
            CashfreeGatewayProvider.normalizeCustomerPhone(request.customerPhone());

        Map<UUID,List<String>> selections = new HashMap<>();
        Map<UUID,Integer> merged=new LinkedHashMap<>();
        for(CheckoutItem i:Optional.ofNullable(request.items()).orElse(List.of())){
            if(i.ticketTypeId()==null||i.quantity()<=0||i.quantity()>props.checkout().maxTicketsPerOrder()) throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_CART","Each ticket quantity is invalid");
            if (i.seats() != null) selections.computeIfAbsent(i.ticketTypeId(), ignored -> new ArrayList<>()).addAll(i.seats());
            merged.merge(i.ticketTypeId(),i.quantity(),Integer::sum);
        }
        int totalQty=merged.values().stream().mapToInt(Integer::intValue).sum();
        if(totalQty<1||totalQty>props.checkout().maxTicketsPerOrder()) throw new ApiException(HttpStatus.BAD_REQUEST,"CART_LIMIT","Too many tickets in one order");

        // Resolve all requested ticket types first, then acquire row locks in database-ID order.
        // Every inventory mutation path (checkout, admin updates, event cancellation) follows the
        // same ticket-type -> event ordering, with ticket types acquired in a deterministic order.
        List<TicketTypeRequest> requestedTypes = new ArrayList<>(merged.size());
        for (Map.Entry<UUID,Integer> entry : merged.entrySet()) {
            TicketTypeRepository.TicketTypeIdentity tt =
        ticketTypes.findIdentityByPublicId(entry.getKey())
            .orElseThrow(() -> new ApiException(
                HttpStatus.NOT_FOUND,
                "TICKET_TYPE_NOT_FOUND",
                "Ticket type not found"
            ));

if (!Objects.equals(tt.getEventId(), event.getId())) {
    throw new ApiException(
        HttpStatus.BAD_REQUEST,
        "INVALID_CART",
        "Ticket type does not belong to this event"
    );
}

requestedTypes.add(new TicketTypeRequest(
        entry.getKey(), tt.getId(), entry.getValue()
));
        }
        requestedTypes.sort(Comparator.comparing(TicketTypeRequest::ticketTypeId));

        Map<Long,String> selectedLabels = new HashMap<>();
        List<TicketType> lockedTypes=new ArrayList<>();
        for(TicketTypeRequest typeRequest:requestedTypes){
            TicketType locked=reservationService.reserve(typeRequest.ticketTypeId(), typeRequest.quantity());
            // ReservationService locks the ticket-type row. Validate the locked snapshot, not the stale
            // pre-lock entity, so price/status/quantity changes cannot bleed into the order.
            validateTicketType(locked,typeRequest.quantity());
            // The ticket type row stays locked until both the hold and the order commit.
            selectedLabels.put(locked.getId(), SeatPlan.select(locked, typeRequest.quantity(),
                    selections.get(locked.getPublicId()), locked.getSeatsPerRow() == null
                            ? Set.of() : reservations.occupiedSeats(locked.getId())));
            lockedTypes.add(locked);
        }
        // Take the event lock only for the final inventory/order commit. This preserves the cancellation/update
        // race guarantee without serializing all buyers on the same event row for the entire checkout transaction.
        Event lockedEvent=events.findByIdForUpdate(event.getId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"EVENT_NOT_FOUND","Event not found"));
        Instant commitNow = Instant.now();
        String commitBookingBlock = bookingBlockCode(lockedEvent, commitNow);
        if (commitBookingBlock != null) {
            throw new ApiException(HttpStatus.CONFLICT, commitBookingBlock, bookingBlockMessage(commitBookingBlock));
        }
        // Resolve all prices from locked rows at one instant, even if the cutoff passed during lock acquisition.
        long total=0;
        for (TicketType locked : lockedTypes) {
            long price = locked.priceAt(commitNow);
            total = Math.addExact(total,Math.multiplyExact(price,merged.get(locked.getPublicId())));
        }
        if(total<=0) throw new ApiException(HttpStatus.CONFLICT,"FREE_CHECKOUT_UNSUPPORTED","Zero-value checkout is not enabled for this deployment");
        EventOffer.Quote offer = request.offerCode() == null ? null :
                EventOffer.quote(EventOffer.read(jdbc,lockedEvent.getId()),request.offerCode(),lockedTypes,merged,commitNow);
        if (offer != null) total = offer.payableMinor();
        if ((offer != null || request.expectedTotalMinor() != null || lockedTypes.stream().anyMatch(t -> t.getStepAt()!=null)) && !Objects.equals(request.expectedTotalMinor(),total))
            throw new ApiException(HttpStatus.CONFLICT,"PRICE_CHANGED","The price changed. Review your order before paying.");
        Instant expires=Instant.now().plus(props.reservation().effectiveHold());
        Order order=new Order(); order.setOrderNumber(orderNumber()); order.setEventId(lockedEvent.getId()); order.setCustomerName(request.customerName().trim());
        if (offer != null) { order.setOfferCode(offer.code()); order.setDiscountMinor(offer.discountMinor()); }
        order.setCustomerEmail(request.customerEmail().trim().toLowerCase(java.util.Locale.ROOT)); order.setCustomerPhone(normalizePhone(request.customerPhone())); order.setTotalMinorUnits(total); order.setCurrency(lockedEvent.getCurrency());

        order.setStatus(Enums.OrderStatus.AWAITING_PAYMENT); order.setIdempotencyKey(request.idempotencyKey());
        String checkoutSessionToken = newCheckoutSessionToken();
        order.setCheckoutSessionHash(hashCheckoutSession(checkoutSessionToken));
        order=orders.saveAndFlush(order);
        if (group!=null) GroupBookingService.claim(jdbc,group,order.getId(),lockedTypes,totalQty);
        EnterpriseLog.info(log, "order.created", "event.category", "order", "order.id", order.getId(), "order.number", order.getOrderNumber(), "event.id", order.getEventId(), "order.total_minor", order.getTotalMinorUnits(), "order.status", order.getStatus().name());
        for(TicketType tt:lockedTypes){
            int q=merged.get(tt.getPublicId());
            OrderItem oi=new OrderItem(); oi.setOrderId(order.getId()); oi.setTicketTypeId(tt.getId()); oi.setQuantity(q); oi.setUnitPriceMinor(EventOffer.unit(tt.priceAt(commitNow),offer == null ? 0 : offer.percentOff())); oi.setSubtotalMinor(Math.multiplyExact(oi.getUnitPriceMinor(),q)); items.save(oi);
            TicketReservation r=new TicketReservation(); r.setOrderId(order.getId()); r.setTicketTypeId(tt.getId()); r.setQuantity(q); r.setStatus(Enums.ReservationStatus.HELD); r.setExpiresAt(expires); r.setSeatLabels(selectedLabels.get(tt.getId())); reservations.save(r);
        }
        Payment p=new Payment(); p.setOrderId(order.getId()); p.setAmountMinor(total); p.setCurrency(order.getCurrency()); p.setProvider(event.getPaymentProvider()); p.setStatus(Enums.PaymentStatus.CREATED); p.setRazorpayOrderState("NOT_CREATED"); p.setRazorpayOrderAttempts(0); payments.saveAndFlush(p);
        audit.log(null,"ORDER_CREATED","ORDER",order.getPublicId().toString(),null);
        return new LocalCheckout(order.getId(), checkoutSessionToken, false);
    }

    public CheckoutResponse provisionPaymentOrder(Long orderId){ EnterpriseLog.debug(log, "payment.order.provision.requested", "event.category", "payment", "order.id", orderId); return provisionPaymentOrder(orderId, null); }

    private CheckoutResponse provisionPaymentOrder(Long orderId, String checkoutSessionToken){
        return provisionPaymentOrder(orderId, checkoutSessionToken, false);
    }

    private CheckoutResponse provisionPaymentOrder(Long orderId, String checkoutSessionToken, boolean retry) {
        // Wait outside the database transaction. Never replay a gateway call on a busy lock.
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        int delay = 40;
        do {
            try (var lock = locks.tryAcquire("payment-order:" + orderId, Duration.ofSeconds(90))) {
                if (lock.acquired()) {
                    CheckoutResponse response = provisionLocked(orderId, checkoutSessionToken);
                    if (retry) {
                        tx.executeWithoutResult(status -> {
                            Order order = orders.findByIdForUpdate(orderId).orElseThrow();
                            if (order.getStatus()!=Enums.OrderStatus.AWAITING_PAYMENT && order.getStatus()!=Enums.OrderStatus.CREATED)
                                throw new ApiException(HttpStatus.CONFLICT, "ORDER_CLOSED", "This order is no longer payable");
                            order.setCheckoutSessionHash(hashCheckoutSession(checkoutSessionToken));
                        });
                    }
                    return response;
                }
            }
            if (!retry) break;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
            delay = Math.min(200, delay * 2);
        } while (System.nanoTime() < deadline);
        throw new ApiException(HttpStatus.CONFLICT,"CHECKOUT_BUSY","Checkout is being initialized; please retry");
    }

    private CheckoutResponse provisionLocked(Long orderId, String checkoutSessionToken) {
            ProviderOrderContext context = tx.execute(status -> {
                Order o=orders.findByIdForUpdate(orderId).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
                Payment p=payments.findByOrderId(o.getId()).orElseThrow(()->new ApiException(HttpStatus.CONFLICT,"PAYMENT_MISSING","Payment record missing"));
                if(o.getStatus()==Enums.OrderStatus.CONFIRMED) throw new ApiException(HttpStatus.CONFLICT,"ORDER_ALREADY_CONFIRMED","Order is already confirmed");
                Event event = events.findByIdForUpdate(o.getEventId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"EVENT_NOT_FOUND","Event not found"));
                Instant now = Instant.now();
                List<TicketReservation> heldReservations = reservations.findByOrderIdOrderByIdAsc(o.getId());
                boolean reservationLive = !heldReservations.isEmpty()
                        && heldReservations.stream().allMatch(r -> r.getStatus() == Enums.ReservationStatus.HELD && r.getExpiresAt().isAfter(now));
                String bookingBlock = bookingBlockCode(event, now);
                boolean eventOpen = bookingBlock == null;
                if(!reservationLive || !eventOpen){
                    reservationService.releaseOrder(o.getId());
                    o.setStatus(eventOpen ? Enums.OrderStatus.EXPIRED : Enums.OrderStatus.CANCELLED);
                    p.setProviderLastError(eventOpen ? "Reservation expired before payment order creation" : bookingBlockMessage(bookingBlock));
                    p.setRazorpayOrderState(p.getProviderOrderId()==null ? "NOT_CREATED" : p.getRazorpayOrderState());
                    payments.save(p);
                    return new ProviderOrderContext(o.getId(),o.getPublicId(),o.getOrderNumber(),p.getProviderOrderId(),p.getAmountMinor(),p.getCurrency(),minReservationExpiry(o.getId()),false, eventOpen ? "RESERVATION_EXPIRED" : bookingBlock, p.getRazorpayOrderState(),o.getCustomerName(),o.getCustomerEmail(),o.getCustomerPhone(),p.getProvider());
                }
                if(p.getProviderOrderId()!=null) return new ProviderOrderContext(o.getId(),o.getPublicId(),o.getOrderNumber(),p.getProviderOrderId(),p.getAmountMinor(),p.getCurrency(),minReservationExpiry(o.getId()),true,null, p.getRazorpayOrderState(),o.getCustomerName(),o.getCustomerEmail(),o.getCustomerPhone(),p.getProvider());
                // Preserve the state from before this request. A fresh NOT_CREATED payment should
                // create its provider order directly; receipt lookup is only needed after a prior
                // attempt may have reached the provider but failed before local persistence.
                String priorProviderOrderState = p.getRazorpayOrderState();
                p.setRazorpayOrderState("CREATING"); p.setRazorpayOrderAttempts(p.getRazorpayOrderAttempts()+1); payments.save(p);
                return new ProviderOrderContext(o.getId(),o.getPublicId(),o.getOrderNumber(),null,p.getAmountMinor(),p.getCurrency(),minReservationExpiry(o.getId()),true,null,priorProviderOrderState,o.getCustomerName(),o.getCustomerEmail(),o.getCustomerPhone(),p.getProvider());
            });
            if(context == null) throw new ApiException(HttpStatus.CONFLICT,"CHECKOUT_INITIALIZATION_FAILED","Checkout could not be initialized");
            if(!context.payable()){
                throw new ApiException(HttpStatus.CONFLICT,context.blockCode(),"The checkout can no longer accept payment. Please start a new checkout.");
            }
            if(context.providerOrderId()!=null){
                // A stale local provider id is recoverable: clear only when the provider explicitly
                // confirms that resource does not exist. Transient provider failures remain fail-closed.
                try {
                    var providerOrder=gateways.forProvider(context.provider()).fetchOrder(context.providerOrderId());
                    if(providerOrder.amount()!=context.amountMinor() || !context.currency().equalsIgnoreCase(providerOrder.currency()) || !context.orderNumber().equals(providerOrder.receipt()))
                        throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_PROVIDER_MISMATCH","The provider order does not match this checkout");
                if("paid".equalsIgnoreCase(providerOrder.status())){
                    var providerPayments = gateways.forProvider(context.provider()).fetchPaymentsForOrder(providerOrder.id());
                    var providerPayment = selectProviderPaymentForReconciliation(
                            payments.findByOrderId(context.orderId()).orElseThrow(), providerPayments);
                    if(providerPayment.isPresent()){
                        var pp=providerPayment.get();
                        if(reconcileProviderRefundsIfPresent(context.orderId(),pp)) {
                            throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_REFUND_RECONCILIATION_PENDING","A provider refund is present; ticket issuance is paused until refund reconciliation completes");
                        } else {
                            var reconciled=reconcileCapturedPayment(findPaymentId(context.orderId()),pp);
                            if("FULFILLED".equals(reconciled.status())) throw new ApiException(HttpStatus.CONFLICT,"ORDER_ALREADY_CONFIRMED","Payment was already completed; retrieve the ticket from order recovery");
                            if("REFUND_PENDING".equals(reconciled.status())) completeQueuedRefundIfNeeded(findPaymentId(context.orderId()),"Provider payment captured after checkout recovery");
                        }
                    }
                    throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_RECOVERY_PENDING","This payment session is already marked paid at the provider. Retrieve the ticket from order recovery.");
                }
                    return responseForCheckout(context, checkoutSessionToken);
                } catch (ApiException ex) {
                    if (ex.status() != HttpStatus.NOT_FOUND || !"PAYMENT_PROVIDER_NOT_FOUND".equals(ex.code())) throw ex;
                    tx.executeWithoutResult(s -> payments.findByOrderId(context.orderId()).ifPresent(p -> {
                        p.setProviderOrderId(null);
                        p.setRazorpayOrderId(null);
                        p.setProviderPublicKey(null);
                        p.setProviderSessionId(null);
                        p.setRazorpayOrderState("NOT_CREATED");
                        p.setProviderLastError(null);
                        payments.save(p);
                    }));
                    // Continue into receipt-based recovery/creation below.
                }
            }
            Optional<PaymentGatewayProvider.ProviderOrder> recovered = Optional.empty();
            if (!"NOT_CREATED".equalsIgnoreCase(context.providerOrderState())) {
                // A fresh order has never been sent to the provider, so don't issue a predictable
                // GET that returns 404 before every first checkout. States such as CREATING and
                // RECOVERY_PENDING are ambiguous: search by stable receipt before making a retry.
                try { recovered = gateways.forProvider(context.provider()).findOrderByReceipt(context.orderNumber()); }
                catch (RuntimeException ex) {
                    tx.executeWithoutResult(s->{ payments.findByOrderId(context.orderId()).ifPresent(p->{p.setRazorpayOrderState("RECOVERY_PENDING");p.setProviderLastError(ex.getClass().getSimpleName());payments.save(p);}); });
                    throw ex;
                }
            }
            if(recovered.isPresent()) {
                var providerOrder=recovered.get();
                if(providerOrder.amount()!=context.amountMinor() || !context.currency().equalsIgnoreCase(providerOrder.currency()) || !context.orderNumber().equals(providerOrder.receipt()))
                    throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_PROVIDER_MISMATCH","A provider order with this receipt does not match this checkout");
                tx.executeWithoutResult(s->{ payments.findByOrderId(context.orderId()).ifPresent(p->{p.setProviderOrderId(providerOrder.id()); if(p.getProvider()==Enums.PaymentProvider.RAZORPAY)p.setRazorpayOrderId(providerOrder.id()); p.setProviderPublicKey(providerOrder.publicKey());p.setProviderSessionId(providerOrder.sessionId());p.setRazorpayOrderState("READY");paymentStateMachine.transition(p,Enums.PaymentStatus.PENDING);p.setProviderLastError(null);payments.save(p);}); });
                if("paid".equalsIgnoreCase(providerOrder.status())) {
                    var recoveredPayments = gateways.forProvider(context.provider()).fetchPaymentsForOrder(providerOrder.id());
                    var recoveredPayment = selectProviderPaymentForReconciliation(
                            payments.findByOrderId(context.orderId()).orElseThrow(), recoveredPayments);
                    if(recoveredPayment.isPresent()) {
                        var rpPayment=recoveredPayment.get();
                        Long localPaymentId=payments.findByOrderId(context.orderId()).orElseThrow().getId();
                        if(reconcileProviderRefundsIfPresent(localPaymentId, rpPayment)) {
                            throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_REFUND_RECONCILIATION_PENDING","A provider refund is present; ticket issuance is paused until refund reconciliation completes.");
                        } else {
                            var reconciled=reconcileCapturedPayment(localPaymentId, rpPayment);
                            if("FULFILLED".equals(reconciled.status())) throw new ApiException(HttpStatus.CONFLICT,"ORDER_ALREADY_CONFIRMED","Payment was already completed; retrieve the ticket from order recovery");
                            if("REFUND_PENDING".equals(reconciled.status())) {
                                completeQueuedRefundIfNeeded(localPaymentId,"Provider payment captured during receipt-based checkout recovery");
                            }
                        }
                    }
                    throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_RECOVERY_PENDING","This payment session is already marked paid at the provider. Please use order recovery while we finish reconciliation.");
                }
                return new CheckoutResponse(context.publicId().toString(),context.orderNumber(),context.provider().name(),providerOrder.id(),providerOrder.publicKey(),providerOrder.sessionId(),context.amountMinor(),context.currency(),context.reservationExpiresAt(),providerCheckoutMode(context.provider()),checkoutSessionToken,props.checkout().sessionTtl().toSeconds());
            }
            if(!"NOT_CREATED".equalsIgnoreCase(context.providerOrderState())) {
                // The lookup above is authoritative: an empty result means the provider does not
                // have an order for this merchant receipt, so it is safe to re-enter creation.
                // We must not permanently brick checkout merely because a previous network call
                // timed out after local state was moved to RECOVERY_PENDING/CREATING.
                tx.executeWithoutResult(s->{ payments.findByOrderId(context.orderId()).ifPresent(p->{
                    p.setRazorpayOrderState("NOT_CREATED");
                    p.setProviderLastError(null);
                    payments.save(p);
                }); });
            }
            PaymentGatewayProvider.ProviderOrder rp;
            try { rp=gateways.forProvider(context.provider()).createOrder(context.amountMinor(),context.currency(),context.orderNumber(), context.customerName(), context.customerEmail(), context.customerPhone(), context.reservationExpiresAt()); }
            catch (RuntimeException ex) {
                // A timeout may mean Razorpay created the order even though the response was lost. Re-check by receipt before retrying.
                try {
                    var retryLookup=gateways.forProvider(context.provider()).findOrderByReceipt(context.orderNumber());
                    if(retryLookup.isPresent()) {
                        var providerOrder=retryLookup.get();
                        if(providerOrder.amount()==context.amountMinor()
                                && context.currency().equalsIgnoreCase(providerOrder.currency())
                                && context.orderNumber().equals(providerOrder.receipt())) {
                            tx.executeWithoutResult(s->{ payments.findByOrderId(context.orderId()).ifPresent(p->{p.setProviderOrderId(providerOrder.id()); if(p.getProvider()==Enums.PaymentProvider.RAZORPAY)p.setRazorpayOrderId(providerOrder.id()); p.setProviderPublicKey(providerOrder.publicKey());p.setProviderSessionId(providerOrder.sessionId());p.setRazorpayOrderState("READY");paymentStateMachine.transition(p,Enums.PaymentStatus.PENDING);p.setProviderLastError(null);payments.save(p);}); });
                            return new CheckoutResponse(context.publicId().toString(),context.orderNumber(),context.provider().name(),providerOrder.id(),providerOrder.publicKey(),providerOrder.sessionId(),context.amountMinor(),context.currency(),context.reservationExpiresAt(),providerCheckoutMode(context.provider()),checkoutSessionToken,props.checkout().sessionTtl().toSeconds());
                        }
                    }
                } catch (RuntimeException ignored) { }
                tx.executeWithoutResult(s->{ payments.findByOrderId(context.orderId()).ifPresent(p->{p.setRazorpayOrderState("RECOVERY_PENDING");p.setProviderLastError(ex.getClass().getSimpleName());payments.save(p);}); });
                throw ex;
            }
            tx.executeWithoutResult(s->{
                Payment p=payments.findByOrderId(context.orderId()).orElseThrow();
                if(p.getProviderOrderId()==null){p.setProviderOrderId(rp.id()); if(p.getProvider()==Enums.PaymentProvider.RAZORPAY)p.setRazorpayOrderId(rp.id()); p.setProviderPublicKey(rp.publicKey());p.setProviderSessionId(rp.sessionId());p.setRazorpayOrderState("READY");paymentStateMachine.transition(p,Enums.PaymentStatus.PENDING);p.setProviderLastError(null);payments.save(p);}
            });
            return new CheckoutResponse(context.publicId().toString(),context.orderNumber(),context.provider().name(),rp.id(),rp.publicKey(),rp.sessionId(),context.amountMinor(),context.currency(),context.reservationExpiresAt(),providerCheckoutMode(context.provider()),checkoutSessionToken,props.checkout().sessionTtl().toSeconds());
    }

    public VerifyResponse verifyAndConfirm(VerifyRequest req){
        EnterpriseLog.info(log, "payment.verification.started", "event.category", "payment", "provider.order.id", req.providerOrderId());
        String client=req.clientKey()==null?"unknown":req.clientKey();
        Duration verifyWindow=Duration.ofSeconds(props.rateLimit().windowSeconds());
        String orderKey=req.providerOrderId()==null?"unknown":hashForRateLimit(req.providerOrderId().trim());
        if(!rateLimits.allow("payment-verify:"+client,Math.max(5,props.rateLimit().publicCheckoutPerWindow()/2),verifyWindow)
                || !rateLimits.allow("payment-verify-order:"+orderKey,5,verifyWindow))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"RATE_LIMITED","Too many payment verification attempts");
        Payment p=payments.findByProviderOrderId(req.providerOrderId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"PAYMENT_NOT_FOUND","Payment session not found"));
        var lock=locks.tryAcquire("checkout-verify:"+p.getId(),java.time.Duration.ofSeconds(90));
        if(!lock.acquired()) throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_VERIFY_BUSY","Payment verification is already in progress; please retry");
        try {
            Payment lockedPayment=payments.findById(p.getId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"PAYMENT_NOT_FOUND","Payment session not found"));
            Order verifiedOrder=orders.findById(lockedPayment.getOrderId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
            // Idempotent replay after fulfillment is read-only. Do not issue fresh ticket access
            // tokens merely because someone knows a provider order reference.
            if(verifiedOrder.getStatus()==Enums.OrderStatus.CONFIRMED) {
                if (matchesCheckoutSession(verifiedOrder, req.checkoutSessionToken())) return response(verifiedOrder);
                return confirmedStatusOnlyResponse(verifiedOrder);
            }
            if(req.checkoutSessionToken()==null || req.checkoutSessionToken().isBlank())
                throw new ApiException(HttpStatus.UNAUTHORIZED,"CHECKOUT_SESSION_REQUIRED","Checkout session is missing or expired");
            if(!validCheckoutSessionToken(req.checkoutSessionToken()))
                throw new ApiException(HttpStatus.UNAUTHORIZED,"CHECKOUT_SESSION_INVALID","Checkout session is invalid or expired");
            if(!matchesCheckoutSession(verifiedOrder, req.checkoutSessionToken()))
                throw new ApiException(HttpStatus.UNAUTHORIZED,"CHECKOUT_SESSION_INVALID","Checkout session is invalid or expired");
            PaymentGatewayProvider gateway=gateways.forPayment(lockedPayment);
            PaymentGatewayProvider.ProviderPayment provider;
            if(lockedPayment.getProvider()==Enums.PaymentProvider.RAZORPAY){
                if(req.providerPaymentId()==null||req.providerPaymentId().isBlank()||!gateway.verifyPaymentSignature(lockedPayment.getProviderOrderId(),req.providerPaymentId(),req.providerSignature()))
                    throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_PAYMENT_SIGNATURE","Payment verification failed");
                provider=gateway.fetchPayment(req.providerPaymentId());
            } else {
                List<PaymentGatewayProvider.ProviderPayment> cashfreePayments = gateway.fetchPaymentsForOrder(lockedPayment.getProviderOrderId());
                cashfreePayments.forEach(attempt -> recordProviderAttempt(lockedPayment, attempt));
                Optional<PaymentGatewayProvider.ProviderPayment> captured = selectCapturedPayment(lockedPayment, req.providerPaymentId(), cashfreePayments);
                if (captured.isEmpty()) {
                    // Cashfree redirects here for both success and user-cancelled/failed attempts.
                    // A missing captured payment is therefore a normal non-final state, not a client error.
                    Order pendingOrder=orders.findById(lockedPayment.getOrderId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
                    boolean inProgress = cashfreePayments.stream().anyMatch(x ->
                            !x.captured()
                                    && !"failed".equalsIgnoreCase(x.status())
                                    && !"cancelled".equalsIgnoreCase(x.status())
                                    && !"user_dropped".equalsIgnoreCase(x.status()));
                    boolean failed = !inProgress && !cashfreePayments.isEmpty()
                            && cashfreePayments.stream().allMatch(x ->
                                "failed".equalsIgnoreCase(x.status())
                                        || "cancelled".equalsIgnoreCase(x.status())
                                        || "user_dropped".equalsIgnoreCase(x.status()));
                    // A failed/abandoned earlier attempt must not hide a newer pending attempt.
                    EnterpriseLog.debug(log, "payment.verification.pending", "event.category", "payment", "order.id", pendingOrder.getId(), "order.number", pendingOrder.getOrderNumber(), "payment.status", failed ? "CANCELLED" : "PENDING");
                    return new VerifyResponse(pendingOrder.getPublicId().toString(), pendingOrder.getOrderNumber(),
                            failed ? "CANCELLED" : "PENDING", List.of(), null);
                }
                provider=captured.get();
            }
            tx.executeWithoutResult(status->{
                Payment current=payments.findByIdForUpdate(lockedPayment.getId()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"PAYMENT_NOT_FOUND","Payment session not found"));
                if(current.getStatus()==Enums.PaymentStatus.REFUNDED || current.getStatus()==Enums.PaymentStatus.REFUND_PENDING)
                    throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_NOT_REUSABLE","This payment is already closed for ticket issuance");
                validateProviderPayment(current,provider);
                if(current.getProviderPaymentId()!=null && !Objects.equals(current.getProviderPaymentId(),provider.id()))
                    throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_ID_MISMATCH","A different payment is already associated with this order");
                current.setProviderPaymentId(provider.id()); if(current.getProvider()==Enums.PaymentProvider.RAZORPAY)current.setRazorpayPaymentId(provider.id());
                current.setRazorpaySignature(req.providerSignature());
                paymentStateMachine.transition(current,Enums.PaymentStatus.CAPTURED);
                payments.save(current);
            });
            CaptureReconciliation result=reconcileCapturedPayment(lockedPayment.getId(),provider);
            if ("REFUND_PENDING".equals(result.status())) {
                completeQueuedRefundIfNeeded(lockedPayment.getId(), "Reservation expired, event closed, or order no longer payable before payment capture");
                Order pendingOrder=orders.findByOrderNumber(result.orderNumber()).orElseThrow();
                tx.executeWithoutResult(status->{
                    orders.findByIdForUpdate(pendingOrder.getId()).ifPresent(order -> { order.setCheckoutSessionHash(null); orders.save(order); });
                });
                EnterpriseLog.warn(log, "payment.verification.refund_pending", "event.category", "payment",
                        "order.id", pendingOrder.getId(), "order.number", pendingOrder.getOrderNumber(), "refund.required", true);
                return new VerifyResponse(pendingOrder.getPublicId().toString(), result.orderNumber(), "REFUND_PENDING", List.of(), customerTransactionId(pendingOrder));
            }
            Order o=orders.findByOrderNumber(result.orderNumber()).orElseThrow();
            tx.executeWithoutResult(status->{
                Order lockedOrder=orders.findByIdForUpdate(o.getId()).orElseThrow();
                if(lockedOrder.getCheckoutSessionHash()==null) return;
                if(!validCheckoutSessionToken(req.checkoutSessionToken()) || !MessageDigest.isEqual(lockedOrder.getCheckoutSessionHash().getBytes(StandardCharsets.US_ASCII),hashCheckoutSession(req.checkoutSessionToken()).getBytes(StandardCharsets.US_ASCII)))
                    throw new ApiException(HttpStatus.UNAUTHORIZED,"CHECKOUT_SESSION_INVALID","Checkout session is invalid or expired");
                lockedOrder.setCheckoutSessionHash(null);
                orders.save(lockedOrder);
            });
            return response(o);
        } finally { lock.close(); }
    }

    public CaptureReconciliation reconcileCapturedPayment(Long paymentId, PaymentGatewayProvider.ProviderPayment provider){
        return tx.execute(status -> {
            Payment p=payments.findByIdForUpdate(paymentId).orElseThrow();
            if(p.getStatus()==Enums.PaymentStatus.REFUNDED) return new CaptureReconciliation(findOrderNumber(p.getOrderId()),"REFUNDED");
            validateProviderPayment(p, provider);
            Order o=orders.findByIdForUpdate(p.getOrderId()).orElseThrow();
            Event event=events.findById(o.getEventId()).orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,"EVENT_NOT_FOUND","Event no longer exists"));
            if(p.getProviderPaymentId()!=null && !Objects.equals(p.getProviderPaymentId(), provider.id()))
                throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_ID_MISMATCH","A different payment is already associated with this order");
            recordProviderAttempt(p, provider);
            p.setProviderPaymentId(provider.id()); if(p.getProvider()==Enums.PaymentProvider.RAZORPAY)p.setRazorpayPaymentId(provider.id());
            if(p.getStatus()==Enums.PaymentStatus.REFUND_PENDING) {
                // A provider capture can legitimately arrive after local compensation was queued.
                // Never regress REFUND_PENDING to CAPTURED; preserve the compensation state.
                payments.save(p);
                return new CaptureReconciliation(o.getOrderNumber(),"REFUND_PENDING");
            }
            if(o.getStatus()==Enums.OrderStatus.CONFIRMED){
                paymentStateMachine.transition(p,Enums.PaymentStatus.COMPLETED);
                payments.save(p);
                return new CaptureReconciliation(o.getOrderNumber(),"FULFILLED");
            }
            List<TicketReservation> rs=reservations.findByOrderIdForUpdate(o.getId());
            Instant now=Instant.now();
            boolean reservationValid=!rs.isEmpty() && rs.stream().allMatch(r->r.getStatus()==Enums.ReservationStatus.HELD && r.getExpiresAt().isAfter(now));
            boolean eventOpen=PublicEventService.bookingWindowOpen(event, now);
            boolean orderPayable=o.getStatus()==Enums.OrderStatus.CREATED || o.getStatus()==Enums.OrderStatus.AWAITING_PAYMENT;
            if(!reservationValid || !eventOpen || !orderPayable){
                // A provider capture may legitimately arrive while the local payment is still
                // PENDING/FAILED/CANCELLED. Record the financial fact first, then queue compensation.
                transitionToCapturedBeforeRefund(p);
                paymentStateMachine.transition(p,Enums.PaymentStatus.REFUND_PENDING); payments.save(p);
                reservationService.releaseOrder(o.getId());
                if(o.getStatus()!=Enums.OrderStatus.CONFIRMED) o.setStatus(Enums.OrderStatus.CANCELLED);
                // Return REFUND_PENDING so the caller queues compensation immediately after this transaction commits.
                // The reconciliation sweep is the durable fallback if the caller is interrupted.
                return new CaptureReconciliation(o.getOrderNumber(),"REFUND_PENDING");
            }
            paymentStateMachine.transition(p,Enums.PaymentStatus.CAPTURED); payments.save(p);
            fulfillOrderLocked(o,p,rs);
            return new CaptureReconciliation(o.getOrderNumber(),"FULFILLED");
        });
    }

    /**
     * Closes an unpaid local checkout only after the provider confirms a terminal order state
     * and its payment list contains no captured/refunded/unknown/in-flight attempt. A timeout,
     * HTTP error, missing provider resource, or unfamiliar status must never be treated as proof
     * that no charge occurred.
     */
    public boolean reconcileTerminalUncapturedPayment(Long paymentId,
            PaymentGatewayProvider.ProviderOrder providerOrder,
            List<PaymentGatewayProvider.ProviderPayment> providerAttempts) {
        var outcome = TerminalPaymentOutcome.classify(providerOrder, providerAttempts);
        if (outcome.isEmpty()) return false;
        Boolean closed = tx.execute(status -> {
            Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow();
            if (payment.getStatus() == Enums.PaymentStatus.CAPTURED
                    || payment.getStatus() == Enums.PaymentStatus.COMPLETED
                    || payment.getStatus() == Enums.PaymentStatus.REFUND_PENDING
                    || payment.getStatus() == Enums.PaymentStatus.REFUNDED) return false;
            if (payment.getProviderOrderId() == null
                    || !Objects.equals(payment.getProviderOrderId(), providerOrder.id())) return false;
            Order order = orders.findByIdForUpdate(payment.getOrderId()).orElseThrow();
            if (order.getStatus() == Enums.OrderStatus.CONFIRMED) return false;
            if (providerOrder.amount() != payment.getAmountMinor()
                    || !payment.getCurrency().equalsIgnoreCase(providerOrder.currency())
                    || !order.getOrderNumber().equals(providerOrder.receipt())) {
                throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_PROVIDER_MISMATCH",
                        "The terminal provider order does not match the local checkout");
            }
            for (PaymentGatewayProvider.ProviderPayment attempt : providerAttempts) {
                if (attempt.id() != null && !attempt.id().isBlank()) {
                    if (!Objects.equals(payment.getProviderOrderId(), attempt.orderId())
                            || attempt.amount() != payment.getAmountMinor()
                            || !payment.getCurrency().equalsIgnoreCase(attempt.currency())) {
                        throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_PROVIDER_MISMATCH",
                                "A provider payment attempt does not match the local checkout");
                    }
                    recordProviderAttempt(payment, attempt);
                }
            }
            Enums.PaymentStatus target = outcome.get();
            if (payment.getStatus() != Enums.PaymentStatus.FAILED
                    && payment.getStatus() != Enums.PaymentStatus.CANCELLED
                    && payment.getStatus() != target) paymentStateMachine.transition(payment, target);
            payment.setProviderLastError(null);
            payment.setLastReconciledAt(Instant.now());
            payments.save(payment);
            reservationService.releaseOrder(order.getId());
            Event event = events.findById(order.getEventId()).orElse(null);
            order.setStatus(event != null && event.getStatus() == Enums.EventStatus.CANCELLED
                    ? Enums.OrderStatus.CANCELLED : Enums.OrderStatus.EXPIRED);
            order.setCheckoutSessionHash(null);
            EnterpriseLog.info(log, "payment.reconciliation.provider_terminal_no_capture",
                    "event.category", "recovery", "payment.id", payment.getId(),
                    "order.id", order.getId(), "payment.status", payment.getStatus().name(),
                    "order.status", order.getStatus().name(), "provider.status", providerOrder.status(),
                    "provider.attempt.count", providerAttempts.size());
            return true;
        });
        return Boolean.TRUE.equals(closed);
    }

    public void completeQueuedRefundIfNeeded(Long paymentId,String reason){ refundService.queueCapturedPaymentRefund(paymentId,reason); }

    public boolean reconcileProviderRefundsIfPresent(Long paymentId, PaymentGatewayProvider.ProviderPayment providerPayment){
        if (providerPayment == null || providerPayment.id() == null || providerPayment.id().isBlank()) return false;
        Payment local = payments.findById(paymentId).orElseThrow(() ->
                new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_NOT_FOUND", "Payment for provider refund was not found"));
        boolean refundIndicated = providerPayment.amountRefunded() > 0 || "refunded".equalsIgnoreCase(providerPayment.status());
        if (!refundIndicated) return false;
        if (local.getProvider() != Enums.PaymentProvider.RAZORPAY) {
            // Cashfree refund webhooks are reconciled by CashfreeWebhookService. Keep polling
            // conservative so a provider-specific refund API is never called with a mismatched ID.
            return false;
        }
        List<PaymentGatewayProvider.ProviderRefund> providerRefunds = gateways.forPayment(local).fetchRefundsForPayment(providerPayment.id());
        if (providerRefunds == null || providerRefunds.isEmpty()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "REFUND_LEDGER_UNAVAILABLE",
                    "Provider reports a refund but no refund transaction could be retrieved; reconciliation is deferred");
        }
        boolean activeRefundPresent = false;
        for (PaymentGatewayProvider.ProviderRefund providerRefund : providerRefunds) {
            if (providerRefund == null || providerRefund.id() == null || providerRefund.id().isBlank() || providerRefund.amount() <= 0) continue;
            refundService.reconcileProviderRefund(paymentId, providerRefund.id(), providerRefund.status(), providerRefund.amount(), providerRefund.receipt());
            String status = providerRefund.status() == null ? "" : providerRefund.status().trim().toLowerCase(Locale.ROOT);
            if (!(status.equals("failed") || status.equals("failure") || status.equals("cancelled") || status.equals("canceled") || status.equals("rejected")
                    || status.endsWith("_failed") || status.endsWith("_failure") || status.endsWith("_cancelled") || status.endsWith("_canceled") || status.endsWith("_rejected"))) {
                activeRefundPresent = true;
            }
        }
        return activeRefundPresent;
    }

    /**
     * Provider truth is authoritative once a payment is observed as captured/refunded.
     * Local payment attempts can still be PENDING/FAILED/CANCELLED because the webhook,
     * browser verification and reconciliation paths are intentionally asynchronous.
     */
    private void transitionToCapturedBeforeRefund(Payment p) {
        if (p.getStatus() != Enums.PaymentStatus.CAPTURED
                && p.getStatus() != Enums.PaymentStatus.COMPLETED
                && p.getStatus() != Enums.PaymentStatus.REFUND_PENDING
                && p.getStatus() != Enums.PaymentStatus.REFUNDED) {
            paymentStateMachine.transition(p, Enums.PaymentStatus.CAPTURED);
        }
    }

    private void fulfillOrderLocked(Order o, Payment p, List<TicketReservation> rs){
        List<Ticket> existing=tickets.findByOrderIdOrderByTicketNumberAsc(o.getId());
        if(!existing.isEmpty()){o.setStatus(Enums.OrderStatus.CONFIRMED);paymentStateMachine.transition(p,Enums.PaymentStatus.COMPLETED);return;}
        for(TicketReservation r:rs){ if(r.getStatus()!=Enums.ReservationStatus.HELD || !r.getExpiresAt().isAfter(Instant.now())) throw new ApiException(HttpStatus.CONFLICT,"RESERVATION_EXPIRED","Ticket reservation expired"); reservationService.confirmSale(r.getTicketTypeId(),r.getQuantity()); r.setStatus(Enums.ReservationStatus.CONFIRMED); }
        List<OrderItem> orderItems=items.findByOrderId(o.getId());
        Map<Long,String[]> labels = new HashMap<>();
        for (TicketReservation hold : rs) if (hold.getSeatLabels() != null)
            labels.put(hold.getTicketTypeId(), hold.getSeatLabels().split(","));
        for(OrderItem oi:orderItems){
            for(int i=0;i<oi.getQuantity();i++){
                Ticket t=new Ticket();
                String[] seats = labels.get(oi.getTicketTypeId());
                if (seats != null) t.setSeatLabel(seats[i]);
                t.setOrderId(o.getId());t.setOrderItemId(oi.getId());t.setEventId(o.getEventId());t.setTicketTypeId(oi.getTicketTypeId());t.setAttendeeName(o.getCustomerName());t.setTicketNumber(ticketNumber());t.setStatus(Enums.TicketStatus.ISSUED);String credential=qr.credentialFor(t.getPublicId());t.setQrCredentialHash(qr.hash(credential));tickets.save(t);
            }
        }
        o.setStatus(Enums.OrderStatus.CONFIRMED);paymentStateMachine.transition(p,Enums.PaymentStatus.COMPLETED);audit.log(o.getUserId(),"TICKETS_ISSUED","ORDER",o.getPublicId().toString(),null);
        ticketMail.sendAfterCommit(o.getId()); // best-effort email after commit; never affects the sale
    }

    public void transitionPaymentForWebhook(Payment payment, Enums.PaymentStatus target){ paymentStateMachine.transition(payment,target); payments.save(payment); }

    public void failPayment(String providerOrderId,String reason){
        EnterpriseLog.warn(log, "payment.marked_failed", "event.category", "payment", "provider.order.id", providerOrderId, "reason", reason);
        tx.executeWithoutResult(status->{
            payments.findByProviderOrderId(providerOrderId).ifPresent(found->{
                Payment p=payments.findByIdForUpdate(found.getId()).orElseThrow();
                if(p.getStatus()==Enums.PaymentStatus.COMPLETED||p.getStatus()==Enums.PaymentStatus.CAPTURED||p.getStatus()==Enums.PaymentStatus.REFUND_PENDING||p.getStatus()==Enums.PaymentStatus.REFUNDED)return;
                // A failed payment attempt does not prove that the Razorpay order can no longer succeed.
                // Keep the order payable while recording the latest attempt failure; reconciliation will
                // determine the authoritative provider state later.
                paymentStateMachine.transition(p,Enums.PaymentStatus.PENDING);
                p.setFailureReason(reason);
                p.setRazorpayOrderState("READY");
                payments.save(p);
            });
        });
    }

    /** Persist every provider transaction reference without replacing the authoritative successful payment ID. */
    public void recordProviderAttempt(Payment payment, PaymentGatewayProvider.ProviderPayment provider) {
        if (provider == null || provider.id() == null || provider.id().isBlank()) return;
        String providerPaymentId = provider.id();
        PaymentAttempt existing = paymentAttempts.findByProviderPaymentId(providerPaymentId).orElse(null);
        Enums.PaymentStatus attemptStatus = toAttemptStatus(provider.status(), provider.captured());

        if (existing != null) {
            if (!Objects.equals(existing.getPaymentId(), payment.getId())) {
                throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_ATTEMPT_COLLISION",
                        "Provider payment reference is already associated with another order");
            }
            existing.setProviderOrderId(provider.orderId());
            existing.setStatus(attemptStatus);
            existing.setAmountMinor(provider.amount());
            existing.setCurrency(provider.currency());
            existing.setProviderMessage(provider.errorDescription());
            paymentAttempts.save(existing);
            return;
        }

        // Do not use saveAndFlush + catch here: PostgreSQL marks the surrounding transaction
        // rollback-only after a unique-key violation. ON CONFLICT keeps the race inside SQL.
        int inserted = paymentAttempts.insertIgnoreDuplicate(
                payment.getId(),
                payment.getProvider().name(),
                providerPaymentId,
                provider.orderId(),
                attemptStatus.name(),
                provider.amount(),
                provider.currency(),
                provider.errorDescription());

        if (inserted == 0) {
            PaymentAttempt concurrent = paymentAttempts.findByProviderPaymentId(providerPaymentId)
                    .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,
                            "PAYMENT_ATTEMPT_CONCURRENCY", "Provider payment attempt could not be reconciled"));
            if (!Objects.equals(concurrent.getPaymentId(), payment.getId())) {
                throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_ATTEMPT_COLLISION",
                        "Provider payment reference is already associated with another order");
            }
        }
    }

    private Enums.PaymentStatus toAttemptStatus(String status, boolean captured) {
        if (captured || "captured".equalsIgnoreCase(status) || "success".equalsIgnoreCase(status)) return Enums.PaymentStatus.CAPTURED;
        if ("failed".equalsIgnoreCase(status)) return Enums.PaymentStatus.FAILED;
        if ("cancelled".equalsIgnoreCase(status) || "user_dropped".equalsIgnoreCase(status)) return Enums.PaymentStatus.CANCELLED;
        return Enums.PaymentStatus.PENDING;
    }

    private boolean matchesCheckoutSession(Order order, String token) {
        if (token == null || token.isBlank() || !validCheckoutSessionToken(token)) return false;
        String storedHash = order.getCheckoutSessionHash();
        return storedHash != null && MessageDigest.isEqual(
                storedHash.getBytes(StandardCharsets.US_ASCII),
                hashCheckoutSession(token).getBytes(StandardCharsets.US_ASCII));
    }

    private String customerTransactionId(Order order) {
        Payment payment = payments.findByOrderId(order.getId()).orElse(null);
        if (payment == null) return null;
        boolean customerVisibleStatus = payment.getStatus() == Enums.PaymentStatus.CAPTURED
                || payment.getStatus() == Enums.PaymentStatus.COMPLETED
                || payment.getStatus() == Enums.PaymentStatus.REFUND_PENDING
                || payment.getStatus() == Enums.PaymentStatus.REFUNDED;
        if (customerVisibleStatus && payment.getProviderPaymentId() != null
                && !payment.getProviderPaymentId().isBlank()) {
            return payment.getProviderPaymentId();
        }
        // Cashfree may record a provider payment/attempt before the primary payment row is fully reconciled.
        // Only expose a reference from an attempt that reached a money-moving/success state.
        return paymentAttempts.findFirstByPaymentIdAndStatusInOrderByLastSeenAtDesc(
                        payment.getId(), List.of(Enums.PaymentStatus.CAPTURED,
                                Enums.PaymentStatus.COMPLETED, Enums.PaymentStatus.REFUND_PENDING,
                                Enums.PaymentStatus.REFUNDED))
                .map(PaymentAttempt::getProviderPaymentId)
                .filter(value -> value != null && !value.isBlank())
                .orElse(null);
    }

    private VerifyResponse confirmedStatusOnlyResponse(Order order) {
        // Provider order identifiers are not authorization. A replay may establish the final state,
        // but secure ticket credentials are only emitted on the session-bound response.
        return new VerifyResponse(order.getPublicId().toString(), order.getOrderNumber(),
                order.getStatus().name(), List.of(), null);
    }

    public VerifyResponse response(Order o){
        List<TicketRef> refs=tickets.findByOrderIdOrderByTicketNumberAsc(o.getId()).stream()
                .filter(t -> t.getTransferredAt() == null)
                .map(t->new TicketRef(t.getPublicId(),t.getTicketNumber(),accessTokens.issue(t.getPublicId()))).toList();
        EnterpriseLog.info(log, "payment.verification.completed", "event.category", "payment",
                "order.id", o.getId(), "order.number", o.getOrderNumber(), "order.status", o.getStatus().name(),
                "ticket.count", refs.size());
        return new VerifyResponse(o.getPublicId().toString(),o.getOrderNumber(),o.getStatus().name(),refs,customerTransactionId(o));
    }
    public CheckoutResponse existingResponse(Order o){return provisionPaymentOrder(o.getId());}

    /**
     * Reconciles local payments for which provider-order creation did not complete.
     * Kept on the primary order service to avoid an extra Spring component/classpath
     * boundary that caused stale-class failures on Windows/OneDrive workspaces.
     */
    @Scheduled(fixedDelayString = "${app.razorpay.order-recovery-sweep:30000}")
    @ConditionalOnProperty(prefix="app.worker", name="enabled", havingValue="true", matchIfMissing=true)
    public void recoverMissingProviderOrders(){
        if (!workerEnabled) return;
        locks.withLock("job:provider-order-recovery", java.time.Duration.ofSeconds(55), this::recoverMissingProviderOrdersLocked);
    }
    private void recoverMissingProviderOrdersLocked(){
        // Bounded look-back window plus per-payment rotation: abandoned checkouts must not starve newer ones.
        Instant now = Instant.now();
        var candidates = payments.findMissingProviderOrderCandidates(
                List.of(Enums.PaymentStatus.CREATED, Enums.PaymentStatus.PENDING,
                        Enums.PaymentStatus.PAYMENT_INITIATED, Enums.PaymentStatus.AUTHORIZED),
                List.of(Enums.OrderStatus.CREATED, Enums.OrderStatus.AWAITING_PAYMENT),
                now.minus(Duration.ofHours(Math.max(1, recoveryWindowHours))),
                now.minusMillis(Math.max(0, recoveryRecheckMs)),
                org.springframework.data.domain.PageRequest.of(0, 100));
        for (var payment : candidates) {
            try {
                provisionPaymentOrder(payment.getOrderId());
            } catch (Exception ex) {
                EnterpriseLog.warn(log, "payment.provider_order_recovery.failed", "event.category", "payment", "payment.id", payment.getId(), "error.type", ex.getClass().getSimpleName());
            } finally {
                try { payments.markReconciled(payment.getId(), Instant.now()); } catch (Exception ignored) { }
            }
        }
    }
    private Optional<PaymentGatewayProvider.ProviderPayment> selectCapturedPayment(Payment localPayment, String requestedPaymentId, List<PaymentGatewayProvider.ProviderPayment> paymentsForOrder) {
        List<PaymentGatewayProvider.ProviderPayment> candidates = paymentsForOrder.stream()
                .filter(x -> x.amount() == localPayment.getAmountMinor() && localPayment.getCurrency().equalsIgnoreCase(x.currency()))
                .filter(x -> "captured".equalsIgnoreCase(x.status()) && x.captured())
                .toList();
        String requested = requestedPaymentId == null ? null : requestedPaymentId.trim();
        if (requested != null && !requested.isBlank()) {
            return candidates.stream().filter(x -> requested.equals(x.id())).findFirst();
        }
        if (localPayment.getProviderPaymentId() != null && !localPayment.getProviderPaymentId().isBlank()) {
            return candidates.stream().filter(x -> localPayment.getProviderPaymentId().equals(x.id())).findFirst();
        }
        if (candidates.size() == 1) return Optional.of(candidates.get(0));
        if (candidates.size() > 1) {
            throw new ApiException(HttpStatus.CONFLICT, "MULTIPLE_CAPTURED_PAYMENTS", "Multiple captured payments were found for this order; use the provider transaction ID to reconcile the order");
        }
        return Optional.empty();
    }

    Optional<PaymentGatewayProvider.ProviderPayment> selectProviderPaymentForReconciliation(Payment localPayment, List<PaymentGatewayProvider.ProviderPayment> paymentsForOrder) {
        List<PaymentGatewayProvider.ProviderPayment> candidates = paymentsForOrder.stream()
                .filter(x -> x.amount() == localPayment.getAmountMinor() && localPayment.getCurrency().equalsIgnoreCase(x.currency()))
                .filter(x -> "captured".equalsIgnoreCase(x.status()) || "refunded".equalsIgnoreCase(x.status()))
                .toList();
        if (localPayment.getProviderPaymentId() != null && !localPayment.getProviderPaymentId().isBlank()) {
            return candidates.stream().filter(x -> localPayment.getProviderPaymentId().equals(x.id())).findFirst();
        }
        if (candidates.size() == 1) return Optional.of(candidates.get(0));
        if (candidates.size() > 1) {
            throw new ApiException(HttpStatus.CONFLICT, "MULTIPLE_CAPTURED_PAYMENTS", "Multiple provider payments were found for this order; reconcile using the provider transaction ID");
        }
        return Optional.empty();
    }

    public void validateProviderPayment(Payment p,PaymentGatewayProvider.ProviderPayment provider){
        if(provider.id()==null||!Objects.equals(p.getProviderOrderId(),provider.orderId())) throw new ApiException(HttpStatus.BAD_REQUEST,"PAYMENT_MISMATCH","Payment does not belong to this order");
        if(provider.amount()!=p.getAmountMinor()||!p.getCurrency().equalsIgnoreCase(provider.currency())) throw new ApiException(HttpStatus.BAD_REQUEST,"PAYMENT_AMOUNT_MISMATCH","Payment amount could not be verified");
        if(!"captured".equalsIgnoreCase(provider.status()) || !provider.captured()) throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_NOT_CAPTURED","Payment has not been captured yet");
        if(provider.amountRefunded()>0) throw new ApiException(HttpStatus.CONFLICT,"PAYMENT_PARTIALLY_REFUNDED","Payment has already been refunded and cannot be issued as a new ticket purchase");
    }
    public record PublicEventControllerTicket(UUID ticketId,String ticketNumber,String accessToken){}
    public record RecoveryOrder(String orderNumber,Enums.OrderStatus status,String eventName,List<PublicEventControllerTicket> tickets,String transactionId){}
    /**
     * Resume an existing unpaid order after validating its order number and original checkout email.
     * This deliberately does not create another local order: provisionPaymentOrder reuses and validates
     * the existing provider order, while a fresh HttpOnly checkout-session token enables verification.
     */
    public CheckoutResponse recoverCheckout(String reference, String email) {
        String normalized = reference == null ? "" : reference.trim().toUpperCase(Locale.ROOT);
        String normalizedEmail = email == null ? "" : email.trim();
        if (!normalized.matches("^LK-[A-Z0-9]{12}$") || normalizedEmail.isBlank()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }

        Order candidate = orders.findByOrderNumber(normalized)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        if (!candidate.getCustomerEmail().equalsIgnoreCase(normalizedEmail)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }

        // Serialize session rotation for this order so concurrent recovery requests cannot race.
        var recoveryLock = locks.tryAcquire("checkout-recovery:" + candidate.getId(), Duration.ofSeconds(90));
        if (!recoveryLock.acquired()) {
            throw new ApiException(HttpStatus.CONFLICT, "CHECKOUT_RECOVERY_BUSY",
                    "Checkout recovery is already in progress. Please retry shortly.");
        }
        try {
            Long orderId = tx.execute(status -> {
                Order order = orders.findByIdForUpdate(candidate.getId())
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
                if (!order.getCustomerEmail().equalsIgnoreCase(normalizedEmail)) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
                }
                if (order.getStatus() != Enums.OrderStatus.CREATED
                        && order.getStatus() != Enums.OrderStatus.AWAITING_PAYMENT) {
                    throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE",
                            "This order is no longer awaiting payment. Check its current status in order recovery.");
                }
                Payment payment = payments.findByOrderId(order.getId())
                        .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "PAYMENT_MISSING", "Payment record missing"));
                if (!isRecoverablePaymentStatus(payment.getStatus())) {
                    throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE",
                            "This order cannot resume checkout. Check its current status in order recovery.");
                }
                return order.getId();
            });
            if (orderId == null) {
                throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE", "This order cannot resume checkout");
            }

            // Provision first: if the provider call fails, do not invalidate any existing checkout cookie.
            String checkoutSessionToken = newCheckoutSessionToken();
            CheckoutResponse response = provisionPaymentOrder(orderId, checkoutSessionToken);

            tx.executeWithoutResult(status -> {
                Order order = orders.findByIdForUpdate(orderId)
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
                if (!order.getCustomerEmail().equalsIgnoreCase(normalizedEmail)) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
                }
                if (order.getStatus() == Enums.OrderStatus.CONFIRMED) {
                    throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_CONFIRMED",
                            "Payment was confirmed while recovery was in progress. Retrieve the ticket from order recovery.");
                }
                if (order.getStatus() != Enums.OrderStatus.CREATED
                        && order.getStatus() != Enums.OrderStatus.AWAITING_PAYMENT) {
                    throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE",
                            "This order is no longer awaiting payment. Check its current status in order recovery.");
                }
                Payment payment = payments.findByOrderId(order.getId())
                        .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "PAYMENT_MISSING", "Payment record missing"));
                if (!isRecoverablePaymentStatus(payment.getStatus())) {
                    throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE",
                            "This order cannot resume checkout. Check its current status in order recovery.");
                }
                order.setCheckoutSessionHash(hashCheckoutSession(checkoutSessionToken));
                orders.saveAndFlush(order);
            });
            return response;
        } finally {
            recoveryLock.close();
        }
    }

    private boolean isRecoverablePaymentStatus(Enums.PaymentStatus status) {
        return status == Enums.PaymentStatus.CREATED
                || status == Enums.PaymentStatus.PENDING
                || status == Enums.PaymentStatus.PAYMENT_INITIATED;
    }

    public RecoveryOrder findForRecovery(String reference,String email){
        String normalized=reference.trim();
        Order o;
        if(normalized.matches("(?i)^LK-[A-Z0-9]{12}$")) {
            o=orders.findByOrderNumber(normalized.toUpperCase()).orElseThrow(()->new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
        } else {
            Optional<Payment> providerPayment = payments.findByProviderPaymentId(normalized);
            if (providerPayment.isPresent()) {
                o = orders.findById(providerPayment.get().getOrderId())
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
            } else {
                PaymentAttempt attempt = paymentAttempts.findByProviderPaymentId(normalized)
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
                Payment localPayment = payments.findById(attempt.getPaymentId())
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
                o = orders.findById(localPayment.getOrderId())
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found"));
            }
        }
        if(!o.getCustomerEmail().equalsIgnoreCase(email.trim()))throw new ApiException(HttpStatus.NOT_FOUND,"ORDER_NOT_FOUND","Order not found");
        Event e=events.findById(o.getEventId()).orElseThrow();
        List<PublicEventControllerTicket> ts = o.getStatus() == Enums.OrderStatus.CONFIRMED
                ? tickets.findByOrderIdOrderByTicketNumberAsc(o.getId()).stream()
                    .filter(t -> t.getTransferredAt() == null)
                    .filter(t -> t.getStatus() != Enums.TicketStatus.CANCELLED && t.getStatus() != Enums.TicketStatus.REFUNDED)
                    .map(t -> new PublicEventControllerTicket(t.getPublicId(), t.getTicketNumber(), accessTokens.issue(t.getPublicId())))
                    .toList()
                : List.of();
        return new RecoveryOrder(o.getOrderNumber(),o.getStatus(),e.getName(),ts,customerTransactionId(o));
    }
    static String bookingBlockCode(Event event, Instant now) {
        if (event == null || event.getStatus() != Enums.EventStatus.PUBLISHED) return "EVENT_CLOSED";
        Instant eventEnd = event.getEndsAt() != null ? event.getEndsAt() : event.getStartsAt();
        if (eventEnd == null || !eventEnd.isAfter(now)) return "EVENT_CLOSED";
        if (event.getBookingStartsAt() != null && event.getBookingStartsAt().isAfter(now)) return "BOOKING_NOT_STARTED";
        Instant bookingEnd = event.getBookingEndsAt() != null ? event.getBookingEndsAt() : eventEnd;
        if (!bookingEnd.isAfter(now)) return "BOOKING_CLOSED";
        return null;
    }

    private String bookingBlockMessage(String code) {
        if ("BOOKING_NOT_STARTED".equals(code)) return "Ticket sales for this event have not opened yet";
        if ("BOOKING_CLOSED".equals(code)) return "Ticket sales for this event are closed";
        return "This event is no longer open for sale";
    }

    private boolean sameCheckoutRequest(Order o, CheckoutRequest request){
        if (!Objects.equals(o.getOfferCode(),EventOffer.normalize(request.offerCode())) ||
                ((o.getOfferCode()!=null || request.expectedTotalMinor()!=null) && !Objects.equals(o.getTotalMinorUnits(),request.expectedTotalMinor()))) return false;
        if(!Objects.equals(o.getCustomerName(),request.customerName().trim())) return false;
        if(!Objects.equals(o.getCustomerEmail(),request.customerEmail().trim().toLowerCase(java.util.Locale.ROOT))) return false;
        if(!Objects.equals(normalizePhone(o.getCustomerPhone()),normalizePhone(request.customerPhone()))) return false;
        Event event=events.findByPublicId(request.eventId()).orElse(null);
        if(event==null || !Objects.equals(event.getId(),o.getEventId())) return false;
        Map<Long,List<String>> requestedSeats = new HashMap<>();
        Map<Long,Integer> expected=new HashMap<>();
        for(CheckoutItem item:Optional.ofNullable(request.items()).orElse(List.of())){
            if(item.ticketTypeId()==null || item.quantity()<=0) return false;
            TicketType tt=ticketTypes.findByPublicId(item.ticketTypeId()).orElse(null);
            if(tt==null || !Objects.equals(tt.getEventId(),o.getEventId())) return false;
            if (item.seats() != null && !item.seats().isEmpty())
                requestedSeats.computeIfAbsent(tt.getId(), ignored -> new ArrayList<>()).addAll(item.seats());
            expected.merge(tt.getId(),item.quantity(),Integer::sum);
        }
        Map<Long,Integer> actual=new HashMap<>();
        for(OrderItem item:items.findByOrderId(o.getId())) actual.put(item.getTicketTypeId(),item.getQuantity());
        for (TicketReservation hold : reservations.findByOrderIdOrderByIdAsc(o.getId())) {
            if (!Objects.equals(hold.getSeatLabels(), SeatPlan.canonical(requestedSeats.remove(hold.getTicketTypeId())))) return false;
        }
        return requestedSeats.isEmpty() && actual.equals(expected);
    }
    private ProviderOrderContext context(Long orderId){Order o=orders.findById(orderId).orElseThrow();Payment p=payments.findByOrderId(orderId).orElseThrow();return new ProviderOrderContext(orderId,o.getPublicId(),o.getOrderNumber(),p.getProviderOrderId(),p.getAmountMinor(),p.getCurrency(),minReservationExpiry(orderId),true,null,p.getRazorpayOrderState(),o.getCustomerName(),o.getCustomerEmail(),o.getCustomerPhone(),p.getProvider());}
    private CheckoutResponse responseForCheckout(ProviderOrderContext c, String checkoutSessionToken){var p=payments.findByOrderId(c.orderId()).orElseThrow();return new CheckoutResponse(c.publicId().toString(),c.orderNumber(),c.provider().name(),c.providerOrderId(),p.getProviderPublicKey(),p.getProviderSessionId(),c.amountMinor(),c.currency(),c.reservationExpiresAt(),providerCheckoutMode(c.provider()),checkoutSessionToken,props.checkout().sessionTtl().toSeconds());}
    private String providerCheckoutMode(Enums.PaymentProvider provider) {
        if (provider != Enums.PaymentProvider.CASHFREE || props.cashfree() == null) return null;
        String baseUrl = props.cashfree().baseUrl();
        return baseUrl != null && baseUrl.toLowerCase(Locale.ROOT).contains("sandbox") ? "sandbox" : "production";
    }

    private record LocalCheckout(Long orderId, String checkoutSessionToken, boolean retry){}
    private record TicketTypeRequest(UUID publicId, Long ticketTypeId, int quantity){}
    private String newCheckoutSessionToken(){
        byte[] b=new byte[32]; secureRandom.nextBytes(b);
        long exp=Instant.now().plus(props.checkout().sessionTtl()).getEpochSecond();
        return "CS1."+Base64.getUrlEncoder().withoutPadding().encodeToString(b)+"."+exp;
    }
    private boolean validCheckoutSessionToken(String token){
        try{
            String[] p=token.split("\\.");
            if(p.length!=3 || !"CS1".equals(p[0]) || p[1].length()<40 || !p[1].matches("[A-Za-z0-9_-]+")) return false;
            long exp=Long.parseLong(p[2]);
            long now=Instant.now().getEpochSecond();
            return exp>=now && exp<=now+Math.max(60L,props.checkout().sessionTtl().toSeconds()+60L);
        }catch(Exception e){ return false; }
    }
    private String hashCheckoutSession(String token){
        if(token==null || token.isBlank()) return "";
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException("Checkout session hashing failed",e);}
    }

    private record ProviderOrderContext(Long orderId,UUID publicId,String orderNumber,String providerOrderId,long amountMinor,String currency,Instant reservationExpiresAt,boolean payable,String blockCode,String providerOrderState,String customerName,String customerEmail,String customerPhone,Enums.PaymentProvider provider){}
    private Instant minReservationExpiry(Long orderId){return reservations.findByOrderIdOrderByIdAsc(orderId).stream().map(TicketReservation::getExpiresAt).min(Instant::compareTo).orElse(Instant.now());}
    private Long findPaymentId(Long orderId){return payments.findByOrderId(orderId).map(Payment::getId).orElseThrow(()->new ApiException(HttpStatus.CONFLICT,"PAYMENT_MISSING","Payment record missing"));}
    private String findOrderNumber(Long orderId){return orders.findById(orderId).map(Order::getOrderNumber).orElse("");}
    private void lockIdempotency(String key){jdbc.queryForObject("select pg_advisory_xact_lock(hashtextextended(?, 0))",(rs,n)->rs.getObject(1),key);}
    private String orderNumber(){return "LK-"+UUID.randomUUID().toString().replace("-","").substring(0,12).toUpperCase();}
    private String ticketNumber(){return "LK-"+UUID.randomUUID().toString().replace("-","").substring(0,10).toUpperCase();}
    private String normalizePhone(String p){return p==null?null:p.trim();}
    private String hashForRateLimit(String value){try{return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private void validateText(String v,String name){if(v==null||v.trim().length()<2||v.trim().length()>120)throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_REQUEST",name+" is required");}
    private void validateEmail(String e){if(e==null||e.length()>255||!e.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_EMAIL","Enter a valid email address");}
    private void validatePhone(String p){if(p==null||p.isBlank())return; if(p.length()>40||!p.matches("^[0-9+()\\- .]{7,40}$"))throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_PHONE","Enter a valid phone number");}
    static void validateTicketType(TicketType tt,int qty){Instant now=Instant.now();if(tt.getStatus()!=Enums.TicketTypeStatus.ACTIVE)throw new ApiException(HttpStatus.CONFLICT,"TICKET_TYPE_CLOSED","Ticket type is not on sale");if(tt.getSaleStartsAt()!=null&&now.isBefore(tt.getSaleStartsAt()))throw new ApiException(HttpStatus.CONFLICT,"SALE_NOT_STARTED","Ticket sales have not started");if(tt.getSaleEndsAt()!=null&&!now.isBefore(tt.getSaleEndsAt()))throw new ApiException(HttpStatus.CONFLICT,"SALE_ENDED","Ticket sales have ended");if(qty<tt.getMinPerOrder()||qty>tt.getMaxPerOrder())throw new ApiException(HttpStatus.BAD_REQUEST,"QUANTITY_LIMIT","Quantity for "+tt.getName()+" must be between "+tt.getMinPerOrder()+" and "+tt.getMaxPerOrder());}
}
