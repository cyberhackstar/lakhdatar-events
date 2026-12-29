package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.security.UserPrincipal;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SettlementService {
    private final JdbcTemplate db;
    private final AuditService audit;

    public record Rate(@NotNull @Min(0) @Max(10000) Integer rateBps, Integer previousBps) {}
    public record Receipt(@NotBlank @Pattern(regexp="[a-zA-Z0-9][a-zA-Z0-9_/-]{5,79}") String reference,
                          @Positive long amountMinor,@NotNull Integer rateBps,long grossMinor,long refundsMinor) {}
    public record Row(UUID eventId,String event,String organizer,String currency,String eventStatus,
                      long grossMinor,long refundsMinor,long netMinor,Integer rateBps,Long commissionMinor,
                      Long payableMinor,long paidMinor,Long balanceMinor,long pending,long discrepancies,
                      String status,String reference,Instant recordedAt) {}
    public record Report(boolean canManage,List<Row> items) {}

    private static final String QUERY = """
        select e.public_id,e.name,o.name as organizer,e.currency,e.status,
            coalesce(r.gross,0) as gross,coalesce(r.refunded,0) as refunded,
            coalesce(r.pending,0) as pending,coalesce(r.discrepancies,0) as discrepancies,
            coalesce(p.rate_bps,c.rate_bps) as rate,coalesce(p.amount_minor,0) as paid,
            p.reference,p.recorded_at,
            (e.status='COMPLETED' or (e.status='ARCHIVED' and exists (select 1 from audit_logs a
              where a.entity_type='EVENT' and a.entity_id=e.public_id::text and a.action='EVENT_COMPLETE'))) as completed
        from events e join organizers o on e.organizer_id=o.id
        left join event_payment_reconciliation r on e.id=r.event_id
        left join event_commissions c on e.id=c.event_id
        left join organizer_payouts p on e.id=p.event_id
        where (e.status<>'DRAFT' or r.event_id is not null)
        """;

    public Report report(UserPrincipal actor) {
        return new Report("ADMIN".equals(actor.role()),rows(actor,null));
    }

    static long commission(long net,int bps) {
        return BigDecimal.valueOf(Math.max(0,net)).multiply(BigDecimal.valueOf(bps,4))
                .setScale(0,RoundingMode.HALF_UP).longValueExact();
    }

    private List<Row> rows(UserPrincipal actor,UUID id) {
        var scope=FinanceService.scope(actor,"e");
        var args=new ArrayList<>(scope.args());
        if (id!=null) args.add(id);
        String sql=QUERY+scope.clause()+(id==null?"":" and e.public_id=?")+" order by e.starts_at desc,e.id desc";
        return db.query(sql,(r,n)->{
            long gross=r.getLong("gross"), refunds=r.getLong("refunded"), net=gross-refunds;
            long pending=r.getLong("pending"), issues=r.getLong("discrepancies"), paid=r.getLong("paid");
            Integer rate=r.getObject("rate",Integer.class);
            Long fee=rate==null?null:commission(net,rate);
            Long payable=fee==null?null:net-fee;
            Long balance=payable==null?null:payable-paid;
            String state=r.getString("status");
            String status;
            if (issues>0 || net<0) status="REVIEW";
            else if (paid>0 && balance!=0) status="ADJUSTMENT";
            else if (pending>0) status="PENDING";
            else if (paid>0) status="PAID";
            else if (net==0 || (payable!=null && payable==0)) status="NO_DUE";
            else if (rate==null) status="RATE_REQUIRED";
            else if (r.getBoolean("completed")) status="READY";
            else status="PENDING";
            var time=r.getTimestamp("recorded_at");
            return new Row(r.getObject("public_id",UUID.class),r.getString("name"),r.getString("organizer"),
                    r.getString("currency"),state,gross,refunds,net,rate,fee,payable,paid,balance,pending,
                    issues,status,r.getString("reference"),time==null?null:time.toInstant());
        },args.toArray());
    }

    private static ApiException changed() {
        return new ApiException(HttpStatus.CONFLICT,"SETTLEMENT_CHANGED","Settlement changed or unavailable. Refresh and review the figures.");
    }

    private long lock(UserPrincipal actor,UUID id) {
        if (actor==null || actor.userId()==null || !"ADMIN".equals(actor.role()))
            throw new ApiException(HttpStatus.FORBIDDEN,"FORBIDDEN","Only admins can change settlements.");
        return db.query("select id from events where public_id=? for update",(r,n)->r.getLong(1),id)
                .stream().findFirst().orElseThrow(SettlementService::changed);
    }

    @Transactional
    public void rate(UserPrincipal actor,UUID id,Rate input) {
        long event=lock(actor,id);
        Row row=rows(actor,id).stream().findFirst().orElseThrow(SettlementService::changed);
        if (row.paidMinor()!=0 || !java.util.Objects.equals(row.rateBps(),input.previousBps())) throw changed();
        db.update("""
            insert into event_commissions(event_id,rate_bps,updated_by) values(?,?,?)
            on conflict(event_id) do update set rate_bps=excluded.rate_bps,
                updated_by=excluded.updated_by,updated_at=now()
            """,event,input.rateBps(),actor.userId());
        audit.log(actor.userId(),"COMMISSION_UPDATED","EVENT",id.toString(),row.rateBps()+"->"+input.rateBps());
    }

    @Transactional
    public void record(UserPrincipal actor,UUID id,Receipt input) {
        long event=lock(actor,id);
        Row row=rows(actor,id).stream().findFirst().orElseThrow(SettlementService::changed);
        if (!"READY".equals(row.status()) || input.amountMinor()!=row.payableMinor()
                || !row.rateBps().equals(input.rateBps()) || input.grossMinor()!=row.grossMinor()
                || input.refundsMinor()!=row.refundsMinor()) throw changed();
        int count=db.update("""
            insert into organizer_payouts(event_id,reference,gross_minor,refunds_minor,rate_bps,
                commission_minor,amount_minor,currency,recorded_by) values(?,?,?,?,?,?,?,?,?)
            on conflict do nothing
            """,event,input.reference().toUpperCase(Locale.ROOT),row.grossMinor(),row.refundsMinor(),
                row.rateBps(),row.commissionMinor(),row.payableMinor(),row.currency(),actor.userId());
        if (count!=1) throw new ApiException(HttpStatus.CONFLICT,"DUPLICATE_PAYOUT","This transfer reference or event is already recorded.");
        audit.log(actor.userId(),"PAYOUT_RECORDED","EVENT",id.toString(),null);
    }
}
