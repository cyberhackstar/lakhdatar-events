package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.config.EnterpriseLog;

import com.neelastack.lakhdatar.domain.Enums;
import com.neelastack.lakhdatar.domain.Event;
import com.neelastack.lakhdatar.domain.EventNotificationJob;
import com.neelastack.lakhdatar.domain.Order;
import com.neelastack.lakhdatar.domain.Payment;
import com.neelastack.lakhdatar.domain.PaymentAttempt;
import com.neelastack.lakhdatar.repository.PaymentRepository;
import com.neelastack.lakhdatar.repository.PaymentAttemptRepository;
import com.neelastack.lakhdatar.domain.Ticket;
import com.neelastack.lakhdatar.domain.TicketMailJob;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.EventRepository;
import com.neelastack.lakhdatar.repository.OrderRepository;
import com.neelastack.lakhdatar.repository.TicketMailJobRepository;
import com.neelastack.lakhdatar.repository.TicketRepository;
import com.neelastack.lakhdatar.security.UserPrincipal;
import jakarta.annotation.PreDestroy;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import com.neelastack.lakhdatar.repository.VenueRepository;
import static com.neelastack.lakhdatar.service.PassEmail.esc;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Emails the buyer / complimentary attendee their tickets (QR code inline + a link to the ticket page).
 *
 * Delivery is best-effort and NEVER part of the sale: a mail failure cannot undo a payment or an issued ticket.
 * The ticket page, the /recover flow and the "Email tickets again" action remain the source of truth.
 * Nothing sensitive is logged (no addresses, links or tokens).
 *
 * Paid-ticket delivery is backed by a small durable database queue. The bounded in-process worker is
 * only an accelerator; a restart cannot silently discard queued mail.
 */
@Service
public class TicketMailService {
    private static final Logger log = LoggerFactory.getLogger(TicketMailService.class);
    public static final String SENT = "SENT", NOT_CONFIGURED = "NOT_CONFIGURED", FAILED = "FAILED", NO_TICKETS = "NO_TICKETS";
    private static final int DEFAULT_WORKER_QUEUE = 100;
    private static final int MAX_ATTEMPTS = 10;
    private static final Duration PROCESSING_TIMEOUT = Duration.ofMinutes(10);

    private final ObjectProvider<JavaMailSender> sender;
    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final PaymentAttemptRepository paymentAttempts;
    private final TicketRepository tickets;
    private final EventRepository events;
    private final VenueRepository venues;
    private final TicketMailJobRepository mailJobs;
    private final AccessTokenService accessTokens;
    private final QrCredentialService qr;
    private final EventAccessService eventAccess;
    private final RateLimitService rateLimits;
    private final TransactionTemplate tx;
    private final String from;
    private final String baseUrl;
    @Value("${app.worker.enabled:true}") private boolean workerEnabled;
    private final ExecutorService worker;

    public TicketMailService(ObjectProvider<JavaMailSender> sender, OrderRepository orders, PaymentRepository payments, PaymentAttemptRepository paymentAttempts, TicketRepository tickets,
                             EventRepository events, VenueRepository venues, TicketMailJobRepository mailJobs,
                             AccessTokenService accessTokens, QrCredentialService qr,
                             EventAccessService eventAccess, RateLimitService rateLimits,
                             TransactionTemplate tx,
                             @Value("${app.mail.from:}") String from,
                             @Value("${app.public-base-url:}") String baseUrl) {
        this.sender = sender; this.orders = orders; this.payments = payments; this.paymentAttempts = paymentAttempts; this.tickets = tickets; this.events = events; this.venues = venues; this.mailJobs = mailJobs;
        this.accessTokens = accessTokens; this.qr = qr; this.eventAccess = eventAccess; this.rateLimits = rateLimits; this.tx = tx;
        this.from = from == null ? "" : from.trim();
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        int queueSize = DEFAULT_WORKER_QUEUE;
        this.worker = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueSize),
                r -> { Thread t = new Thread(r, "ticket-mail"); t.setDaemon(true); return t; },
                new ThreadPoolExecutor.AbortPolicy());
    }

    public boolean isConfigured() { return sender.getIfAvailable() != null && !from.isBlank() && !baseUrl.isBlank(); }

    /** Queues delivery for after the surrounding transaction commits (paid orders). Delivery work is durable. */
    public void sendAfterCommit(Long orderId) {
        if (!isConfigured()) return;
        Runnable queue = () -> {
            try {
                // This runs after the sale transaction has committed. A mail-queue DB failure must
                // never mark the payment/ticket transaction rollback-only. The repair sweep below
                // closes the small crash window between business commit and outbox persistence.
                enqueue(orderId);
                if (workerEnabled) submitOrder(orderId);
            } catch (Exception ex) {
                EnterpriseLog.warn(log, "mail.outbox.enqueue_failed", "event.category", "email", "order.id", orderId,
                        "error.type", ex.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { queue.run(); }
            });
        } else queue.run();
    }

    private void enqueue(Long orderId) {
        tx.executeWithoutResult(status -> {
            Instant now = Instant.now();
            mailJobs.findByOrderId(orderId).ifPresentOrElse(job -> {
                if (job.getStatus() == TicketMailJob.Status.SENT) return;
                job.setStatus(TicketMailJob.Status.PENDING);
                job.setAttempts(0);
                job.setLastError(null);
                job.setSentAt(null);
                job.setNextAttemptAt(now);
                mailJobs.save(job);
            }, () -> {
                TicketMailJob job = new TicketMailJob();
                job.setOrderId(orderId);
                job.setStatus(TicketMailJob.Status.PENDING);
                job.setAttempts(0);
                job.setNextAttemptAt(now);
                mailJobs.save(job);
            });
        });
    }

    private void submitOrder(Long orderId) {
        mailJobs.findByOrderId(orderId).ifPresent(this::submitJob);
    }

    private void submitJob(TicketMailJob job) {
        try {
            worker.submit(() -> processJob(job.getId()));
        } catch (RejectedExecutionException ex) {
            // Durable PENDING state remains in PostgreSQL. The scheduled sweep will retry submission.
            EnterpriseLog.warn(log, "mail.delivery.queue_full", "event.category", "email", "mail.job_id", job.getId());
        }
    }

    private void processJob(Long jobId) {
        Long orderId = tx.execute(status -> mailJobs.findByIdForUpdate(jobId).map(job -> {
            Instant now = Instant.now();
            if (job.getStatus() == TicketMailJob.Status.SENT || job.getStatus() == TicketMailJob.Status.SKIPPED) return null;
            if (job.getStatus() == TicketMailJob.Status.FAILED && job.getAttempts() >= MAX_ATTEMPTS) return null;
            if (job.getStatus() == TicketMailJob.Status.PROCESSING && job.getNextAttemptAt().isAfter(now)) return null;
            job.setStatus(TicketMailJob.Status.PROCESSING);
            job.setAttempts(job.getAttempts() + 1);
            job.setNextAttemptAt(now.plus(PROCESSING_TIMEOUT));
            mailJobs.save(job);
            return job.getOrderId();
        }).orElse(null));
        if (orderId == null) return;

        String result = sendNow(orderId);
        tx.executeWithoutResult(status -> mailJobs.findByIdForUpdate(jobId).ifPresent(job -> {
            Instant now = Instant.now();
            if (SENT.equals(result)) {
                job.setStatus(TicketMailJob.Status.SENT);
                job.setSentAt(now);
                job.setLastError(null);
                job.setNextAttemptAt(now);
            } else if (NOT_CONFIGURED.equals(result) || NO_TICKETS.equals(result)) {
                job.setStatus(TicketMailJob.Status.SKIPPED);
                job.setLastError(result);
                job.setNextAttemptAt(now);
            } else {
                int attempts = job.getAttempts();
                if (attempts >= MAX_ATTEMPTS) {
                    job.setStatus(TicketMailJob.Status.FAILED);
                    job.setLastError("SMTP_SEND_FAILED_AFTER_MAX_ATTEMPTS");
                    job.setNextAttemptAt(now);
                    EnterpriseLog.error(log, "mail.delivery.exhausted", null, "event.category", "email",
                            "mail.job_id", jobId, "mail.delivery.max_attempts", MAX_ATTEMPTS);
                } else {
                    long delay = Math.min(Duration.ofHours(1).toMillis(), 5_000L * (1L << Math.min(8, Math.max(0, attempts - 1))));
                    job.setStatus(TicketMailJob.Status.PENDING);
                    job.setLastError("SMTP_SEND_FAILED");
                    job.setNextAttemptAt(now.plusMillis(delay));
                }
            }
            mailJobs.save(job);
        }));
    }

    @Scheduled(fixedDelayString = "${app.mail-delivery-repair-sweep:30000}")
    @ConditionalOnProperty(prefix="app.worker", name="enabled", havingValue="true", matchIfMissing=true)
    public void repairMissingMailJobs() {
        if (!workerEnabled || !isConfigured()) return;
        Instant since = Instant.now().minus(Duration.ofDays(30));
        for (Order order : orders.findConfirmedPaidWithoutMailJob(Enums.OrderStatus.CONFIRMED, Enums.PaymentStatus.COMPLETED, since, PageRequest.of(0, 100))) {
            try {
                enqueue(order.getId());
                submitOrder(order.getId());
            } catch (Exception ex) {
                EnterpriseLog.warn(log, "mail.delivery.repair_deferred", "event.category", "email", "order.id", order.getId(),
                        "error.type", ex.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.mail-delivery-cleanup-sweep:21600000}")
    @ConditionalOnProperty(prefix="app.worker", name="enabled", havingValue="true", matchIfMissing=true)
    public void cleanupMailHistory() {
        if (!workerEnabled || !isConfigured()) return;
        Instant cutoff = Instant.now().minus(Duration.ofDays(30));
        long deleted = mailJobs.deleteByStatusInAndUpdatedAtBefore(
                List.of(TicketMailJob.Status.SENT, TicketMailJob.Status.SKIPPED, TicketMailJob.Status.FAILED), cutoff);
        if (deleted > 0) EnterpriseLog.info(log, "mail.history.cleaned", "event.category", "email", "mail.rows_deleted", deleted);
    }

    @Scheduled(fixedDelayString = "${app.mail-delivery-sweep:30000}")
    @ConditionalOnProperty(prefix="app.worker", name="enabled", havingValue="true", matchIfMissing=true)
    public void sweepDurableMailQueue() {
        if (!workerEnabled || !isConfigured()) return;
        Instant now = Instant.now();
        List<TicketMailJob> due = mailJobs.findTop100ByStatusInAndNextAttemptAtBeforeOrderByCreatedAtAsc(
                List.of(TicketMailJob.Status.PENDING, TicketMailJob.Status.PROCESSING), now);
        for (TicketMailJob job : due) submitJob(job);
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdown();
    }

    /** Synchronous send used by complimentary issuance and the resend action. Never throws. */
    public String sendNow(Long orderId) {
        if (!isConfigured()) return NOT_CONFIGURED;
        try {
            Order o = orders.findById(orderId).orElse(null);
            if (o == null || o.getCustomerEmail() == null || o.getCustomerEmail().isBlank()) {
                EnterpriseLog.warn(log, "mail.delivery.skipped", "event.category", "email", "order.id", orderId, "mail.reason", "NO_RECIPIENT");
                return NO_TICKETS;
            }
            Event e = events.findById(o.getEventId()).orElse(null);
            List<Ticket> live = tickets.findByOrderIdOrderByTicketNumberAsc(o.getId()).stream()
                    .filter(t -> t.getTransferredAt() == null)
                    .filter(t -> t.getStatus() == Enums.TicketStatus.ISSUED || t.getStatus() == Enums.TicketStatus.CHECKED_IN).toList();
            if (e == null || e.getStatus() == Enums.EventStatus.CANCELLED || live.isEmpty()) {
                EnterpriseLog.warn(log, "mail.delivery.skipped", "event.category", "email", "order.id", orderId, "mail.reason", e == null ? "EVENT_NOT_FOUND" : "NO_LIVE_TICKETS");
                return NO_TICKETS;
            }

            JavaMailSender s = sender.getIfAvailable();
            MimeMessage msg = s.createMimeMessage();
            MimeMessageHelper h = new MimeMessageHelper(msg, true, "UTF-8");
            h.setFrom(from);
            h.setTo(o.getCustomerEmail());
            h.setSubject("Your ticket" + (live.size() > 1 ? "s" : "") + " for " + e.getName());

            Payment payment = payments.findByOrderId(o.getId()).orElse(null);
            String transactionId = null;
            if (payment != null) {
                boolean customerVisibleStatus = payment.getStatus() == Enums.PaymentStatus.CAPTURED
                        || payment.getStatus() == Enums.PaymentStatus.COMPLETED
                        || payment.getStatus() == Enums.PaymentStatus.REFUND_PENDING
                        || payment.getStatus() == Enums.PaymentStatus.REFUNDED;
                if (customerVisibleStatus && payment.getProviderPaymentId() != null
                        && !payment.getProviderPaymentId().isBlank()) {
                    transactionId = payment.getProviderPaymentId();
                } else {
                    transactionId = paymentAttempts.findFirstByPaymentIdAndStatusInOrderByLastSeenAtDesc(
                                    payment.getId(), List.of(Enums.PaymentStatus.CAPTURED,
                                            Enums.PaymentStatus.COMPLETED, Enums.PaymentStatus.REFUND_PENDING,
                                            Enums.PaymentStatus.REFUNDED))
                            .map(PaymentAttempt::getProviderPaymentId)
                            .filter(value -> value != null && !value.isBlank())
                            .orElse(null);
                }
            }
            String start = PassTime.format(e.getStartsAt(), e.getTimezone());
            String venue = e.getVenueId() == null ? "" : venues.findById(e.getVenueId())
                    .map(v -> java.util.stream.Stream.of(v.getName(), v.getAddress(), v.getCity())
                            .filter(part -> part != null && !part.isBlank()).collect(java.util.stream.Collectors.joining(", ")))
                    .orElse("");
            String intro = "Hi " + o.getCustomerName() + ", save your pass before you travel. Each unused code admits one guest. Keep this email private.";
            StringBuilder plain = new StringBuilder(e.getName()).append("\n").append(start).append("\n")
                    .append(venue).append("\n\n").append(intro).append("\n");
            StringBuilder html = new StringBuilder(PassEmail.open("YOUR TICKETS", e.getName(), start))
                    .append("<p><b>").append(esc(venue)).append("</b></p><p>").append(esc(intro)).append("</p>");
            var sectionIds = live.stream().map(Ticket::getTicketTypeId).collect(java.util.stream.Collectors.toSet());
            var sections = new java.util.HashMap<Long,String>();
            if (!sectionIds.isEmpty()) for (Object[] row : tickets.sectionNames(sectionIds))
                sections.put((Long) row[0], (String) row[1]);
            var images = new java.util.LinkedHashMap<String,byte[]>();
            for (int i = 0; i < live.size(); i++) {
                Ticket t = live.get(i);
                String name = sections.getOrDefault(t.getTicketTypeId(), "Admission")
                        + (t.getSeatLabel() == null ? "" : " · Seat " + t.getSeatLabel());
                String label = "PASS " + (i + 1) + " / " + live.size();
                String link = baseUrl + "/ticket/" + t.getPublicId() + "#access=" + URLEncoder.encode(accessTokens.issue(t.getPublicId()), StandardCharsets.UTF_8);
                plain.append("\n").append(label).append(" · ").append(name).append("\n").append(t.getTicketNumber()).append("\n");
                html.append("<div style=\"border-top:2px dashed #d5d1df;padding:22px 0;text-align:center\">")
                        .append("<b style=\"font-size:12px;letter-spacing:2px;color:#615588\">").append(label).append("</b>")
                        .append("<h2 style=\"margin:6px 0;font-size:21px\">").append(esc(name)).append("</h2>")
                        .append("<div>").append(esc(t.getTicketNumber())).append("</div>");
                if (t.getStatus() == Enums.TicketStatus.ISSUED) {
                    String cid = "qr" + i;
                    String uri = qr.pngDataUri(qr.credentialFor(t.getPublicId()));
                    images.put(cid, Base64.getDecoder().decode(uri.substring(uri.indexOf(',') + 1)));
                    html.append("<img src=\"cid:").append(cid).append("\" alt=\"Entry QR code\" width=\"220\" style=\"max-width:100%;height:auto;margin:12px auto;display:block;background:white\"/>");
                } else {
                    html.append("<p>Already checked in</p>");
                    plain.append("Already checked in\n");
                }
                html.append(PassEmail.button(link, "Open ticket")).append("</div>");
                plain.append(link).append("\n");
            }
            html.append("<div style=\"background:#f4f3fa;border-radius:12px;padding:16px;font-size:14px\">")
                    .append("<strong>neelaEvents order number:</strong> ").append(esc(o.getOrderNumber()));
            plain.append("\nneelaEvents order number: ").append(o.getOrderNumber());
            if (transactionId != null) {
                html.append("<br><strong>Payment transaction ID:</strong> ").append(esc(transactionId));
                plain.append("\nPayment transaction ID: ").append(transactionId);
            }
            html.append("</div><p><a href=\"").append(esc(baseUrl)).append("/recover\">Recover tickets</a> with your order number and checkout email.</p>").append(PassEmail.close());
            plain.append("\nRecover tickets: ").append(baseUrl).append("/recover");
            h.setText(plain.toString(), html.toString());
            for (var image : images.entrySet()) h.addInline(image.getKey(), new ByteArrayResource(image.getValue()), "image/png");
            s.send(msg);
            EnterpriseLog.info(log, "mail.delivery.succeeded", "event.category", "email", "order.id", orderId, "ticket.count", live.size());
            return SENT;
        } catch (Exception ex) {
            EnterpriseLog.warn(log, "mail.delivery.failed", "event.category", "email", "order.id", orderId,
                    "error.type", ex.getClass().getSimpleName());
            return FAILED;
        }
    }

    /** Durable event-change mail used by the event-notification outbox. No ticket token is embedded. */
    public String sendEventNotification(EventNotificationJob job) {
        if (!isConfigured()) return NOT_CONFIGURED;
        try {
            Order o = orders.findById(job.getOrderId()).orElse(null);
            if (o == null || o.getEventId() == null || !o.getEventId().equals(job.getEventId())) {
                EnterpriseLog.warn(log, "event.notification.order-mismatch", "event.category", "email",
                        "event.notification.id", job.getId(), "order.id", job.getOrderId(), "event.id", job.getEventId());
                return NO_TICKETS;
            }
            Event e = events.findById(o.getEventId()).orElse(null);
            if (e == null || o.getCustomerEmail() == null || o.getCustomerEmail().isBlank()) return NO_TICKETS;

            JavaMailSender s = sender.getIfAvailable();
            MimeMessage msg = s.createMimeMessage();
            MimeMessageHelper h = new MimeMessageHelper(msg, true, "UTF-8");
            h.setFrom(from);
            h.setTo(o.getCustomerEmail());

            boolean cancelled = job.getKind() == EventNotificationJob.Kind.CANCELLED;
            h.setSubject(cancelled ? "Important update: " + e.getName() + " has been cancelled" : "Important update: " + e.getName() + " has changed");

            String start = PassTime.format(e.getStartsAt(), e.getTimezone());
            String previous = PassTime.format(job.getOldStartsAt(), e.getTimezone());
            String previousEnd = PassTime.format(job.getOldEndsAt(), e.getTimezone());
            String link = baseUrl + "/recover?order=" + URLEncoder.encode(o.getOrderNumber(), StandardCharsets.UTF_8);
            String title = cancelled ? "Event cancelled" : "Event updated";
            String copy = cancelled
                    ? "We’re sorry this event has been cancelled. Your tickets are no longer valid for entry. Eligible refunds are processed automatically. You do not need to pay again."
                    : "Current start: " + start + ". Open your ticket for the latest details and save a fresh copy before travelling.";
            String note = cancelled ? "Keep your order number for your records."
                    : "Previous start: " + previous + ". Previous end: " + previousEnd + ".";
            String order = "Order " + o.getOrderNumber();
            h.setText(title + " · " + e.getName() + "\n" + order + "\n" + copy + "\n" + note + "\n" + link,
                    PassEmail.open(title, e.getName(), order) + "<p>" + esc(copy) + "</p>"
                            + PassEmail.button(link, "Open secure recovery") + "<p>" + esc(note) + "</p>" + PassEmail.close());
            s.send(msg);
            EnterpriseLog.info(log, "event.notification.email.sent", "event.category", "email", "event.notification.kind", job.getKind().name(), "order.id", job.getOrderId());
            return SENT;
        } catch (Exception ex) {
            EnterpriseLog.warn(log, "event.notification.email.failed", "event.category", "email", "event.notification.kind", job.getKind().name(), "order.id", job.getOrderId(), "error.type", ex.getClass().getSimpleName());
            return FAILED;
        }
    }

    /** "Email tickets again": allowed for ADMIN, the organizer's owner, or a manager assigned to the order's event. */
    public String resend(UUID orderPublicId, UserPrincipal actor) {
        Order o = orders.findByPublicId(orderPublicId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        if (!eventAccess.canManageEvent(o.getEventId(), actor.userId(), actor.role()))
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not assigned to this event");
        if (!rateLimits.allow("ticket-resend:" + actor.userId(), 20, Duration.ofHours(1)))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many email requests. Please try again later.");
        return sendNow(o.getId());
    }
}
