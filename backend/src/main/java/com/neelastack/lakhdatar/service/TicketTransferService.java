package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.exception.ApiException;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class TicketTransferService {
    private final JdbcTemplate db;
    private final AccessTokenService access;
    private final QrCredentialService qr;
    private final RateLimitService limits;
    private final TransferMailer mail;

    private static final String VALID = """
        t.status='ISSUED' and t.source='ONLINE_PAYMENT' and t.checked_in_at is null
        and e.status='PUBLISHED' and o.status='CONFIRMED'
        and exists(select 1 from payments p where p.order_id=o.id and p.status in ('CAPTURED','COMPLETED'))
        """;
    private static final String CONTEXT = """
        from tickets t join events e on e.id=t.event_id join orders o on o.id=t.order_id
        """;
    private static ApiException invalid() {
        return new ApiException(HttpStatus.CONFLICT,"TRANSFER_CLOSED","This transfer is unavailable, expired or already completed.");
    }

    private void limit(String key) {
        if (!limits.allow("transfer:"+key,4,Duration.ofHours(1)))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"TRANSFER_LIMIT","Too many requests. Try again later.");
    }

    private record Buyer(long id,String email,String number) {}
    public record Pass(UUID ticketId,String accessToken) {}

    public void request(UUID ticket, String credential, String client) {
        if (!access.verify(credential,ticket)) throw invalid();
        limit("client:"+client);
        limit("pass:"+ticket);
        var owner = db.query("select t.id,o.customer_email,t.ticket_number "+CONTEXT+
                " where t.public_id=? and t.transferred_at is null and e.starts_at>now() and "+VALID,
                (rs,n)->new Buyer(rs.getLong(1),rs.getString(2),rs.getString(3)),ticket)
                .stream().findFirst().orElseThrow(TicketTransferService::invalid);
        UUID token = UUID.randomUUID();
        String hash = qr.hash(token.toString());
        int changed = db.update("""
            insert into ticket_transfers(ticket_id,buyer_hash,expires_at) values (?,?,now()+interval '24 hours')
            on conflict(ticket_id) do update set buyer_hash=excluded.buyer_hash,recipient_hash=null,
              expires_at=excluded.expires_at where ticket_transfers.accepted_at is null
              and (ticket_transfers.expires_at<=now() or (ticket_transfers.recipient_hash is null
                   and ticket_transfers.expires_at<=now()+interval '23 hours 55 minutes'))
            """,owner.id(),hash);
        if (changed==0) throw new ApiException(HttpStatus.CONFLICT,"TRANSFER_PENDING","Check the buyer’s inbox for the existing transfer link.");
        try { mail.send(owner.email(),owner.number(),token,true); }
        catch (RuntimeException ex) {
            db.update("delete from ticket_transfers where buyer_hash=? and recipient_hash is null",hash);
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"MAIL_FAILED","Could not send the transfer email. Try again later.");
    }

    public void invite(UUID token, String email) {
        String hash = qr.hash(token.toString());
        limit("invite:"+hash);
        UUID guest = UUID.randomUUID();
        String guestHash = qr.hash(guest.toString());
        var number = db.query("update ticket_transfers x set recipient_hash=? "+CONTEXT+"""
                where x.ticket_id=t.id and x.buyer_hash=? and x.expires_at>now() and x.recipient_hash is null
                and t.transferred_at is null and e.starts_at>now() and lower(o.customer_email)<>lower(?) and
                """+VALID+" returning t.ticket_number",(rs,n)->rs.getString(1),guestHash,hash,email)
                .stream().findFirst().orElseThrow(TicketTransferService::invalid);
        try { mail.send(email,number,guest,false); }
        catch (RuntimeException ex) {
            db.update("update ticket_transfers set recipient_hash=null where recipient_hash=? and accepted_at is null",guestHash);
            throw unavailable();
        }
    }

    public void cancel(UUID token) {
        if (db.update("delete from ticket_transfers where buyer_hash=? and accepted_at is null",qr.hash(token.toString()))==0)
            throw invalid();
    }

    @Transactional
    public Pass accept(UUID token, String name) {
        String hash = qr.hash(token.toString());
        // Serialize with both the cancellation link and gate scanner. An accepted link only reopens its own pass.
        UUID id = db.query("select t.public_id "+CONTEXT+"""
                join ticket_transfers x on x.ticket_id=t.id
                where x.recipient_hash=? and x.expires_at>now() and coalesce(e.ends_at,e.starts_at)>now()
                and (x.accepted_at is not null or (e.starts_at>now() and t.transferred_at is null)) and
                """+VALID+" for update of x,t",(rs,n)->rs.getObject(1,UUID.class),hash)
                .stream().findFirst().orElseThrow(TicketTransferService::invalid);
        int first = db.update("""
                update ticket_transfers x set accepted_at=now(),buyer_hash=null,
                  expires_at=coalesce(e.ends_at,e.starts_at)
                from tickets t join events e on t.event_id=e.id
                where t.id=x.ticket_id and x.recipient_hash=? and x.accepted_at is null
                """,hash);
        if (first==1) {
            UUID replacement = UUID.randomUUID();
            if (db.update("""
                update tickets set public_id=?,qr_credential_hash=?,attendee_name=?,transferred_at=now(),version=version+1
                where public_id=? and status='ISSUED' and transferred_at is null
                """,replacement,qr.hash(qr.credentialFor(replacement)),name.trim(),id)!=1) throw invalid();
            id = replacement;
        }
        return new Pass(id,access.issue(id));
    }
}
