package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.config.EnterpriseLog;

import com.neelastack.lakhdatar.domain.*;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.*;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class RefundService {
    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final OrderRepository orders;
    private final TicketRepository tickets;
    private final TicketReservationService reservationService;
    private final EventRepository events;
    private final OrganizerMemberRepository members;
    private final PaymentGatewayRouter gateways;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final DistributedLockService locks;
    private final EventAccessService eventAccess;
    private final PaymentStateMachine paymentStateMachine;
    @org.springframework.beans.factory.annotation.Value("${app.refund.max-attempts:8}") private int maxAttempts = 8;
    @org.springframework.beans.factory.annotation.Value("${app.refund.retry-base-delay:30s}") private Duration retryBaseDelay = Duration.ofSeconds(30);
    @org.springframework.beans.factory.annotation.Value("${app.refund.retry-max-delay:6h}") private Duration retryMaxDelay = Duration.ofHours(6);

    public RefundResult refund(UUID paymentPublicId, String reason, Long actorId, String role) {
        long started = System.nanoTime();
        EnterpriseLog.info(log, "refund.requested", "event.category", "payment", "payment.public_id", paymentPublicId, "actor.user_id", actorId, "actor.role", role);
        PreparedRefund prepared = tx.execute(status -> prepareRefund(paymentPublicId, reason, actorId, role, false));
        if (prepared == null) throw new ApiException(HttpStatus.CONFLICT, "REFUND_FAILED", "Refund could not be prepared");
        if (prepared.alreadyQueued()) {
            return new RefundResult(prepared.paymentPublicId(), prepared.refundPublicId().toString(), prepared.amountMinor(), "PROCESSING");
        }
        processRefund(prepared.refundId());
        Refund r = refunds.findById(prepared.refundId()).orElseThrow();
        EnterpriseLog.info(log, "refund.completed_or_queued", "event.category", "payment", "payment.public_id", prepared.paymentPublicId(), "refund.id", r.getPublicId(), "refund.amount_minor", r.getAmountMinor(), "refund.status", r.getStatus().name(), "duration.ms", (System.nanoTime()-started)/1_000_000L);
        return new RefundResult(prepared.paymentPublicId(),
                r.getProviderRefundId() != null ? r.getProviderRefundId() : r.getPublicId().toString(),
                r.getAmountMinor(), r.getStatus().name());
    }

    PreparedRefund queueCapturedPaymentRefund(Long paymentId, String reason) {
        PreparedRefund prepared = tx.execute(status -> {
            Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow();
            return prepareRefund(payment.getPublicId(), reason, null, "SYSTEM", true);
        });
        if (prepared != null && !prepared.alreadyQueued()) processRefund(prepared.refundId());
        return prepared;
    }

    PreparedRefund queueCapturedPaymentRefundOnly(Long paymentId, String reason) {
        return tx.execute(status -> {
            Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow();
            return prepareRefund(payment.getPublicId(), reason, null, "SYSTEM", true);
        });
    }

    private PreparedRefund prepareRefund(UUID publicId, String reason, Long actorId, String role, boolean allowSystem) {
        String rr = reason == null ? "Event cancellation" : reason.trim();
        if (rr.length() > 500) throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REFUND_REASON", "Refund reason is too long");

        Payment p = payments.findByPublicIdForUpdate(publicId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Payment not found"));
        if (p.getStatus() != Enums.PaymentStatus.CAPTURED
                && p.getStatus() != Enums.PaymentStatus.COMPLETED
                && p.getStatus() != Enums.PaymentStatus.REFUND_PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_NOT_ALLOWED", "Payment is not captured");
        }

        Order o = orders.findByIdForUpdate(p.getOrderId()).orElseThrow();
        Event event = events.findById(o.getEventId()).orElseThrow();
        if (!allowSystem && !isFinancialRefundApprover(role, event.getOrganizerId(), actorId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to refund this payment");
        }

        List<Refund> existing = refunds.findAllByPaymentIdOrderByCreatedAtAscIdAsc(p.getId());
        // System callers may race a sweep, cancellation or late capture webhook. Recheck
        // under the payment lock so none can mint a new key for a held refund.
        if (allowSystem && existing.stream().anyMatch(Refund::isManualReviewRequired)) return null;
        long completedMinor = existing.stream()
                .filter(r -> r.getStatus() == Enums.RefundStatus.COMPLETED)
                .mapToLong(Refund::getAmountMinor)
                .sum();
        if (completedMinor >= p.getAmountMinor()) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_EXISTS", "The payment has already been fully refunded");
        }

        Refund activeLocal = existing.stream()
                .filter(r -> r.getProviderRefundId() == null)
                .filter(r -> r.getStatus() == Enums.RefundStatus.PROCESSING)
                .reduce((a, b) -> b)
                .orElse(null);
        if (activeLocal != null) {
            return new PreparedRefund(p.getPublicId(), activeLocal.getId(), activeLocal.getPublicId(), activeLocal.getAmountMinor(), true);
        }

        Refund activeExternal = existing.stream()
                .filter(r -> r.getProviderRefundId() != null)
                .filter(r -> r.getStatus() == Enums.RefundStatus.PROCESSING)
                .findFirst()
                .orElse(null);
        if (activeExternal != null) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_IN_PROGRESS", "A provider refund is still processing for this payment");
        }

        long remainingMinor = p.getAmountMinor() - completedMinor;
        if (remainingMinor <= 0) throw new ApiException(HttpStatus.CONFLICT, "REFUND_EXISTS", "The payment has already been fully refunded");
        if (!allowSystem && tickets.lockForRefund(o.getId()).stream().anyMatch(t -> t.getStatus() == Enums.TicketStatus.CHECKED_IN)) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_NOT_ALLOWED", "A ticket has already been checked in");
        }

        // Keep failed refund attempts as immutable audit history. A new explicit retry gets a
        // fresh local refund ID, provider receipt and idempotency key, preventing a stale provider
        // idempotency result from suppressing a legitimate retry.
        Refund r = new Refund();
        r.setPaymentId(p.getId());
        r.setAmountMinor(remainingMinor);
        r.setReason(rr);
        r.setStatus(Enums.RefundStatus.PROCESSING);
        r.setAttemptCount(0);
        r.setLastError(null);
        r.setNextAttemptAt(Instant.now());
        if (r.getId() == null) refunds.saveAndFlush(r);

        paymentStateMachine.transition(p, Enums.PaymentStatus.REFUND_PENDING);
        o.setStatus(Enums.OrderStatus.CANCELLED);
        tickets.cancelNonCheckedInForOrder(o.getId());
        reservationService.releaseOrder(o.getId());
        audit.log(actorId, "REFUND_QUEUED", "PAYMENT", p.getPublicId().toString(), null);
        EnterpriseLog.info(log, "refund.queued", "event.category", "payment", "payment.id", p.getId(), "payment.public_id", p.getPublicId(), "refund.id", r.getPublicId(), "refund.amount_minor", r.getAmountMinor(), "refund.reason_provided", rr != null && !rr.isBlank(), "refund.reason_length", rr == null ? 0 : rr.length());
        return new PreparedRefund(p.getPublicId(), r.getId(), r.getPublicId(), r.getAmountMinor(), false);
    }

    public void reconcileProviderRefund(Long paymentId, String providerRefundId, String providerStatus, long amountMinor) {
        reconcileProviderRefund(paymentId, providerRefundId, providerStatus, amountMinor, null);
    }

    public void reconcileProviderRefund(Long paymentId, String providerRefundId, String providerStatus, long amountMinor, String providerReceipt) {
        EnterpriseLog.debug(log, "refund.provider_reconciliation.started", "event.category", "payment", "payment.id", paymentId, "provider.refund.id", providerRefundId, "provider.status", providerStatus, "refund.amount_minor", amountMinor);
        if (amountMinor <= 0) throw new ApiException(HttpStatus.BAD_REQUEST, "REFUND_AMOUNT_INVALID", "Provider refund amount must be positive");
        if (providerRefundId == null || providerRefundId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "REFUND_PROVIDER_ID_REQUIRED", "Provider refund identifier is required");
        }
        boolean acquired = locks.withLock("refund-reconcile:" + paymentId, java.time.Duration.ofMinutes(2), () -> {
            tx.executeWithoutResult(status -> reconcileProviderRefundTx(
                    paymentId, providerRefundId.trim(), providerStatus, amountMinor, providerReceipt));
        });
        if (!acquired) throw new ApiException(HttpStatus.CONFLICT, "REFUND_RECONCILIATION_BUSY", "Refund reconciliation is already in progress");
    }

    private void reconcileProviderRefundTx(Long paymentId, String providerRefundId, String providerStatus, long amountMinor, String providerReceipt) {
        Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow(() ->
                new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_NOT_FOUND", "Payment for provider refund was not found"));
        if (amountMinor > payment.getAmountMinor()) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_EVENT_MISMATCH", "Provider refund exceeds the local payment amount");
        }

        List<Refund> existing = refunds.findAllByPaymentIdOrderByCreatedAtAscIdAsc(paymentId);
        Refund r = refunds.findByProviderRefundId(providerRefundId).orElse(null);
        if (r != null && !Objects.equals(r.getPaymentId(), paymentId)) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_PROVIDER_ID_REUSED", "Provider refund is already linked to another payment");
        }

        // A provider ID fixes the amount. A late processing/failed event cannot undo a completed refund.
        if (r != null && r.getAmountMinor() != amountMinor)
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_EVENT_MISMATCH", "Provider refund amount changed for an existing refund");
        if (r != null && r.getStatus() == Enums.RefundStatus.COMPLETED) return;

        // A provider receipt identifies a refund request, but it may legitimately be reused by
        // multiple provider refund records when a provider performs partial/multiple refunds.
        // Reuse a local request only when the amount also matches and it is not already linked
        // to another provider refund; otherwise materialize a separate external refund record.
        if (r == null && providerReceipt != null && !providerReceipt.isBlank()) {
            r = existing.stream()
                    .filter(x -> providerReceipt.trim().equals(x.getProviderReceipt()))
                    .filter(x -> x.getProviderRefundId() == null)
                    .filter(x -> x.getAmountMinor() == amountMinor)
                    .filter(x -> x.getStatus() == Enums.RefundStatus.PROCESSING)
                    .reduce((a, b) -> b)
                    .orElse(null);
        }
        if (r == null) {
            r = new Refund();
            r.setPaymentId(paymentId);
            r.setAmountMinor(amountMinor);
            r.setReason("External provider refund");
            r.setAttemptCount(0);
        }
        if (r.getProviderRefundId() != null && !Objects.equals(r.getProviderRefundId(), providerRefundId)) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_PROVIDER_ID_MISMATCH", "A different provider refund is already linked to this refund");
        }
        Long currentRefundId = r.getId();
        boolean done = isCompletedStatus(providerStatus);
        boolean failed = isFailedStatus(providerStatus);

        long otherCompleted = existing.stream()
                .filter(x -> x.getStatus() == Enums.RefundStatus.COMPLETED)
                .filter(x -> currentRefundId == null || !Objects.equals(x.getId(), currentRefundId))
                .mapToLong(Refund::getAmountMinor)
                .sum();
        if (done && otherCompleted > payment.getAmountMinor() - amountMinor) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_TOTAL_EXCEEDS_PAYMENT", "Provider refunds exceed the local payment amount");
        }

        r.setProviderRefundId(providerRefundId);
        if (providerReceipt != null && !providerReceipt.isBlank()) r.setProviderReceipt(providerReceipt.trim());
        r.setProviderStatus(providerStatus == null ? "" : providerStatus);
        r.setLastAttemptAt(Instant.now());
        r.setAttemptCount(r.getAttemptCount() + 1);
        r.setStatus(done ? Enums.RefundStatus.COMPLETED : (failed ? Enums.RefundStatus.FAILED : Enums.RefundStatus.PROCESSING));
        if (done) {
            r.setManualReviewRequired(false);
            r.setLastError(null);
            r.setNextAttemptAt(Instant.now());
        } else if (failed) {
            r.setNextAttemptAt(nextRetryAt(Math.max(1, r.getAttemptCount())));
        } else {
            // Provider is still processing; this is a state poll, not a new refund attempt.
            r.setNextAttemptAt(Instant.now().plus(Duration.ofMinutes(2)));
        }
        if (r.getId() == null) refunds.saveAndFlush(r);

        long totalCompleted = otherCompleted + (done ? amountMinor : 0);

        // A locally initiated refund request may have been satisfied by several external
        // provider refunds. Do not leave that request stuck in PROCESSING when no single
        // provider refund can represent its full amount. Its provider-linked ledger rows are
        // the source of truth in this case.
        if (done && totalCompleted < payment.getAmountMinor()) {
            existing.stream()
                    .filter(x -> x.getProviderRefundId() == null)
                    .filter(x -> x.getStatus() == Enums.RefundStatus.PROCESSING)
                    .forEach(x -> {
                        x.setStatus(Enums.RefundStatus.FAILED);
                        x.setProviderStatus("PARTIAL_PROVIDER_REFUND");
                        x.setLastError("A partial provider refund was reconciled. Automatic top-up is disabled; retry the remaining refundable balance explicitly.");
                        x.setLastAttemptAt(Instant.now());
                    });
        }

        if (done && totalCompleted >= payment.getAmountMinor()) {
            if (payment.getStatus() != Enums.PaymentStatus.REFUNDED) {
                if (payment.getStatus() != Enums.PaymentStatus.CAPTURED
                        && payment.getStatus() != Enums.PaymentStatus.COMPLETED
                        && payment.getStatus() != Enums.PaymentStatus.REFUND_PENDING) {
                    paymentStateMachine.transition(payment, Enums.PaymentStatus.CAPTURED);
                }
                paymentStateMachine.transition(payment, Enums.PaymentStatus.REFUNDED);
            }
            // An explicit retry or a late provider confirmation has settled the entire payment.
            // Preserve the failed request and its reason. Clear only the rejected submission hold.
            existing.stream().filter(x -> x.isManualReviewRequired() && x.getProviderRefundId() == null
                    && x.getStatus() == Enums.RefundStatus.FAILED && x.getProviderStatus() != null
                    && x.getProviderStatus().startsWith("RZP_")).forEach(x -> x.setManualReviewRequired(false));
            existing.stream()
                    .filter(x -> x.getProviderRefundId() == null)
                    .filter(x -> x.getStatus() == Enums.RefundStatus.PROCESSING)
                    .forEach(x -> {
                        x.setStatus(Enums.RefundStatus.FAILED);
                        x.setProviderStatus("FULFILLED_BY_EXTERNAL_REFUNDS");
                        x.setLastError("Payment was fully refunded through one or more provider refund transactions.");
                        x.setLastAttemptAt(Instant.now());
                    });
            orders.findByIdForUpdate(payment.getOrderId()).ifPresent(o -> {
                o.setStatus(Enums.OrderStatus.CANCELLED);
                reservationService.releaseOrder(o.getId());
            });
            tickets.lockForRefund(payment.getOrderId())
                    .forEach(t -> { if (t.getStatus() != Enums.TicketStatus.CHECKED_IN) t.setStatus(Enums.TicketStatus.REFUNDED); });
            audit.log(null, "REFUND_COMPLETED", "PAYMENT", payment.getPublicId().toString(), null);
        } else if (done) {
            audit.log(null, "PARTIAL_PROVIDER_REFUND_RECONCILED", "PAYMENT", payment.getPublicId().toString(), null);
        } else if (failed) {
            audit.log(null, "PROVIDER_REFUND_FAILED", "PAYMENT", payment.getPublicId().toString(), null);
        }
    }

    public void markManualReviewRequired(Long refundId, String reason) {
        tx.executeWithoutResult(status -> refunds.findByIdForUpdate(refundId).ifPresent(r -> {
            if (!recoverable(r)) return;
            r.setStatus(Enums.RefundStatus.FAILED);
            r.setManualReviewRequired(true);
            r.setLastError(reason == null || reason.isBlank() ? "Manual review required" : safeError(new IllegalStateException(reason)));
            r.setNextAttemptAt(Instant.now());
            audit.log(null, "REFUND_MANUAL_REVIEW_REQUIRED", "REFUND", r.getPublicId().toString(), null);
            EnterpriseLog.error(log, "refund.manual_review_required", null, "event.category", "recovery", "refund.id", r.getPublicId(), "refund.attempt_count", r.getAttemptCount());
        }));
    }

    private static boolean recoverable(Refund r) {
        return r!=null && !r.isManualReviewRequired() &&
                (r.getStatus()==Enums.RefundStatus.PROCESSING || r.getStatus()==Enums.RefundStatus.REQUESTED);
    }

    public void processRefund(Long refundId) {
        Refund pending = refunds.findById(refundId).orElse(null);
        if (!recoverable(pending)) return;
        Payment payment = payments.findById(pending.getPaymentId()).orElse(null);
        if (payment == null || payment.getProviderOrderId() == null) return;
        locks.withLock("refund:" + payment.getId(), java.time.Duration.ofMinutes(3), () -> {
            EnterpriseLog.debug(log, "refund.processing.started", "event.category", "payment", "refund.id", pending.getPublicId(), "payment.id", payment.getId(), "refund.amount_minor", pending.getAmountMinor());
            finalizeFromProvider(pending.getId(), payment);
        });
    }

    private void finalizeFromProvider(Long refundId, Payment payment) {
        Refund pending = refunds.findById(refundId).orElse(null);
        if (!recoverable(pending)) return;
        try {
            PaymentGatewayProvider provider = gateways.forPayment(payment);
            var providerPayments = provider.fetchPaymentsForOrder(payment.getProviderOrderId());
            var providerPayment = selectCapturedProviderPayment(payment, providerPayments);
            if (providerPayment == null || providerPayment.id() == null) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROVIDER_PENDING", "Provider payment is not yet captured and available for refund");
            }

            String receipt = pending.getProviderReceipt();
            String clean = pending.getPublicId().toString().replace("-", "");
            String desired = "LKRF-" + clean.substring(0, 16);
            if (receipt == null && pending.getProviderRefundId() == null) {
                receipt = desired;
                final String rr = receipt;
                tx.executeWithoutResult(s -> refunds.findByIdForUpdate(refundId).filter(RefundService::recoverable).ifPresent(x -> x.setProviderReceipt(rr)));
            }
            String idempotency = "LKREF-" + clean.substring(0, 24);
            final String refundReceipt = receipt;
            var providerRefunds = payment.getProvider() == Enums.PaymentProvider.CASHFREE
                    ? provider.fetchRefundsForOrder(payment.getProviderOrderId())
                    : provider.fetchRefundsForPayment(providerPayment.id());

            // Reconcile every known provider refund for this payment, including refunds created
            // manually in the provider dashboard. Never issue another refund while a provider
            // refund is still processing. This makes provider state authoritative and prevents
            // accidental over-refunds when a previous request succeeded but its response was lost.
            for (var providerRefund : providerRefunds) {
                if (providerRefund.id() == null || providerRefund.id().isBlank() || providerRefund.amount() <= 0) continue;
                reconcileProviderRefund(payment.getId(), providerRefund.id(), providerRefund.status(), providerRefund.amount(), providerRefund.receipt());
            }
            // A callback may have settled this request while provider history was in flight.
            Refund current = refunds.findById(refundId).orElse(null);
            if (!recoverable(current)) return;
            if (current.getProviderRefundId()!=null) {
                // Poll linked records only. A missing or paginated history is never authority to issue again.
                if (providerRefunds.stream().noneMatch(x -> current.getProviderRefundId().equals(x.id())))
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"REFUND_LEDGER_UNAVAILABLE","Linked refund was absent from provider history");
                return;
            }
            boolean hasProcessingProviderRefund = providerRefunds.stream()
                    .anyMatch(x -> x.id() != null && x.amount() > 0 && !isCompletedStatus(x.status()) && !isFailedStatus(x.status()));
            if (hasProcessingProviderRefund) {
                tx.executeWithoutResult(status -> refunds.findByIdForUpdate(refundId).ifPresent(r -> {
                    if (!recoverable(r)) return;
                    r.setProviderStatus("REFUND_PROCESSING");
                    r.setLastAttemptAt(Instant.now());
                    r.setNextAttemptAt(Instant.now().plus(Duration.ofMinutes(2)));
                    r.setStatus(Enums.RefundStatus.PROCESSING);
                }));
                return;
            }

            long completedProviderTotal = providerRefunds.stream()
                    .filter(x -> x.id() != null && x.amount() > 0 && isCompletedStatus(x.status()))
                    .mapToLong(PaymentGatewayProvider.ProviderRefund::amount)
                    .sum();
            long localCompleted = refunds.findAllByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId()).stream()
                    .filter(x -> x.getStatus()==Enums.RefundStatus.COMPLETED).mapToLong(Refund::getAmountMinor).sum();
            if (localCompleted!=completedProviderTotal || providerPayment.amountRefunded()>completedProviderTotal
                    || ("refunded".equalsIgnoreCase(providerPayment.status()) && completedProviderTotal<payment.getAmountMinor()))
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"REFUND_LEDGER_UNAVAILABLE","Refund totals have not reconciled");
            long remainingProviderAmount = payment.getAmountMinor() - completedProviderTotal;
            if (remainingProviderAmount <= 0) return;

            // Only issue the amount represented by this local refund record. If an external/partial
            // provider refund was discovered, reconciliation marks this full-refund request as
            // failed/manual when its amount no longer matches the provider balance. An explicit
            // retry then creates a fresh refund record for the remaining refundable amount.
            final long effectiveRefundAmount = pending.getAmountMinor();
            if (effectiveRefundAmount <= 0 || effectiveRefundAmount != remainingProviderAmount) {
                markManualReviewRequired(refundId,"Refund amount differs from remaining provider balance");
                return;
            }

            if (!recoverable(refunds.findById(refundId).orElse(null))) return;
            var result = provider.refund(providerPayment.id(), payment.getProviderOrderId(), effectiveRefundAmount, pending.getReason(), refundReceipt, idempotency);
            if (result == null || result.id() == null) {
                tx.executeWithoutResult(status -> refunds.findByIdForUpdate(refundId).ifPresent(r -> {
                    if (!recoverable(r)) return;
                    r.setProviderStatus("PENDING");
                    r.setStatus(Enums.RefundStatus.PROCESSING);
                    r.setLastAttemptAt(Instant.now());
                    r.setAttemptCount(r.getAttemptCount() + 1);
                    r.setNextAttemptAt(nextRetryAt(r.getAttemptCount()));
                }));
            } else {
                EnterpriseLog.info(log, "refund.provider_requested", "event.category", "payment", "refund.id", refundId, "payment.id", payment.getId(), "provider", payment.getProvider().name(), "provider.refund.id", result.id(), "refund.amount_minor", result.amount(), "provider.status", result.status());
                reconcileProviderRefund(payment.getId(), result.id(), result.status(), result.amount(), result.receipt());
            }
        } catch (Exception ex) {
            EnterpriseLog.error(log, "refund.processing.failed", ex, "event.category", "payment", "refund.id", refundId, "payment.id", payment.getId(), "error.type", ex.getClass().getSimpleName());
            tx.executeWithoutResult(s -> refunds.findByIdForUpdate(refundId).ifPresent(r -> {
                if (!recoverable(r)) return;
                if (ex instanceof RazorpayService.RefundRejected rejected) {
                    // A concurrent webhook may have supplied a real linked provider refund.
                    if (r.getProviderRefundId() != null) return;
                    r.setProviderStatus(rejected.code());
                }
                r.setLastError(safeError(ex));
                r.setLastAttemptAt(Instant.now());
                r.setAttemptCount(r.getAttemptCount() + 1);
                boolean nonRetryable = ex instanceof ApiException api && (
                        "REFUND_PROVIDER_ID_REUSED".equals(api.code())
                                || "REFUND_PROVIDER_ID_MISMATCH".equals(api.code())
                                || "REFUND_EVENT_MISMATCH".equals(api.code())
                                || "REFUND_TOTAL_EXCEEDS_PAYMENT".equals(api.code()));
                if (ex instanceof RazorpayService.RefundRejected || nonRetryable || r.getAttemptCount() >= Math.max(1, maxAttempts)) {
                    r.setManualReviewRequired(true);
                    r.setStatus(Enums.RefundStatus.FAILED);
                    r.setNextAttemptAt(Instant.now());
                } else {
                    r.setStatus(Enums.RefundStatus.PROCESSING);
                    r.setNextAttemptAt(nextRetryAt(r.getAttemptCount()));
                }
            }));
        }
    }

    private Instant nextRetryAt(int attempt) {
        int exponent = Math.min(Math.max(0, attempt - 1), 10);
        long baseSeconds = Math.max(1L, retryBaseDelay.toSeconds());
        long maxSeconds = Math.max(baseSeconds, retryMaxDelay.toSeconds());
        long delay;
        try { delay = Math.min(maxSeconds, Math.multiplyExact(baseSeconds, 1L << exponent)); }
        catch (ArithmeticException ex) { delay = maxSeconds; }
        long jitter = Math.min(30L, Math.max(0L, delay / 10L));
        return Instant.now().plusSeconds(Math.min(maxSeconds, delay + jitter));
    }

    static PaymentGatewayProvider.ProviderPayment selectCapturedProviderPayment(
            Payment payment, List<PaymentGatewayProvider.ProviderPayment> candidates) {
        String order = payment.getProviderOrderId();
        if (order == null || order.isBlank()) return null;
        List<PaymentGatewayProvider.ProviderPayment> matches = candidates.stream()
                .filter(x -> x != null && x.id() != null && !x.id().isBlank() && order.equals(x.orderId()))
                .filter(x -> x.amount() == payment.getAmountMinor() && payment.getCurrency().equalsIgnoreCase(x.currency()))
                .filter(x -> ("captured".equalsIgnoreCase(x.status()) && x.captured()) || "refunded".equalsIgnoreCase(x.status()))
                .toList();
        if (payment.getProviderPaymentId() != null && !payment.getProviderPaymentId().isBlank()) {
            return matches.stream().filter(x -> payment.getProviderPaymentId().equals(x.id())).findFirst().orElse(null);
        }
        if (matches.size() == 1) return matches.get(0);
        if (matches.size() > 1) {
            throw new ApiException(HttpStatus.CONFLICT, "MULTIPLE_CAPTURED_PAYMENTS", "Multiple provider payments were found for this order; reconcile using the provider transaction ID");
        }
        return null;
    }

    private boolean isCompletedStatus(String status) {
        if (status == null) return false;
        String normalized = status.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("processed")
                || normalized.equals("completed")
                || normalized.equals("success")
                || normalized.equals("successful")
                || normalized.equals("refunded")
                || normalized.endsWith("_processed")
                || normalized.endsWith("_completed")
                || normalized.endsWith("_success");
    }

    private boolean isFailedStatus(String status) {
        if (status == null) return false;
        String normalized = status.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("failed")
                || normalized.equals("failure")
                || normalized.equals("cancelled")
                || normalized.equals("canceled")
                || normalized.equals("rejected")
                || normalized.endsWith("_failed")
                || normalized.endsWith("_failure")
                || normalized.endsWith("_cancelled")
                || normalized.endsWith("_canceled")
                || normalized.endsWith("_rejected");
    }

    private String safeError(Throwable ex) {
        String value = ex.getMessage();
        if (value == null || value.isBlank()) value = ex.getClass().getSimpleName();
        value = value.replaceAll("[\\r\\n\\t]", " ");
        return value.length() > 500 ? value.substring(0, 500) : value;
    }

    private boolean isFinancialRefundApprover(String role, Long organizerId, Long actorId) {
        if ("ADMIN".equalsIgnoreCase(role)) return true;
        if (!"ORGANIZER".equalsIgnoreCase(role) || actorId == null) return false;
        return members.findByOrganizerIdAndUserId(organizerId, actorId)
                .map(m -> "OWNER".equalsIgnoreCase(m.getRole()) || "FINANCE".equalsIgnoreCase(m.getRole()))
                .orElse(false);
    }

    public record PreparedRefund(UUID paymentPublicId, Long refundId, UUID refundPublicId, long amountMinor, boolean alreadyQueued) {}
    public record RefundResult(UUID paymentId, String refundId, long amountMinor, String status) {}
}
