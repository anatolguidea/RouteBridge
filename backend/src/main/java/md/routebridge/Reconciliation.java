package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.time.OffsetDateTime;
import java.util.*;

@RestController
final class Reconciliation {
    private final Db db;
    private final Identity identity;
    private final Execution execution;
    Reconciliation(Db db,Identity identity,Execution execution) { this.db=db;this.identity=identity;this.execution=execution; }

    @GetMapping("/v1/dispatch/reconciliation/{id}/review")
    ResponseEntity<Map<String,Object>> details(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=operator(p,req);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(db.snapshot(()->{
            var row=target(actor.tenant(),id);
            var payload=db.read(row.get("payload"));
            var reason=blocked(actor.tenant(),row,payload);
            var result=new LinkedHashMap<String,Object>();
            result.put("event_id",id);result.put("event_type",payload.path("type").asText());
            result.put("event_code",row.get("event_code"));result.put("received_at",row.get("received_at"));
            result.put("occurred_at",payload.path("occurred_at").asText(null));
            result.put("reported_reason",payload.path("reason").asText(null));
            result.put("delivery_version",row.get("delivery_version"));result.put("address",row.get("address"));
            result.put("delivery_state",row.get("delivery_state"));
            boolean applied=row.get("applied_at")!=null;
            result.put("due_minor",row.get(applied?"application_due_minor":"due_minor"));
            result.put("due_currency",row.get(applied?"application_due_currency":"due_currency"));
            var declared=payload.path("cash_minor");
            result.put("reported_cash_minor",declared.isIntegralNumber()&&declared.canConvertToLong()
                &&declared.longValue()>=0&&declared.longValue()<=100_000_000_000L?declared.longValue():null);
            String declaredCurrency=payload.path("currency").asText("").toUpperCase(Locale.ROOT);
            result.put("reported_currency",declaredCurrency.matches("[A-Z]{3}")?declaredCurrency:null);
            result.put("reported_payment_method",Execution.reportedPaymentMethod(payload));
            result.put("cash_confirmation_required",cashRequired(row,payload));
            result.put("block_code",reason);
            result.put("disposition",applied?"APPLIED":row.get("disposition"));
            result.put("note",row.get(applied?"application_note":"review_note"));
            result.put("confirmed_cash_minor",row.get("confirmed_cash_minor"));
            result.put("confirmed_currency",row.get("confirmed_currency"));
            result.put("confirmed_payment_method",row.get("confirmed_payment_method"));
            return result;
        }));
    }

    @PostMapping("/v1/dispatch/reconciliation/{id}/review")
    Map<String,String> review(Principal p,HttpServletRequest req,@PathVariable UUID id,@RequestBody JsonNode body) {
        var actor=operator(p,req);
        String decision=Problem.text(body,"disposition",30),note=Problem.text(body,"note",500);
        if (decision.equals("APPLIED")) return db.locked(actor.tenant(),()->apply(actor,id,note,body));
        if (!Set.of("DOCUMENTED","DUPLICATE","ESCALATED").contains(decision)) throw Problem.bad("INVALID_RECONCILIATION_DECISION");
        return db.locked(actor.tenant(),()->{
            var row=target(actor.tenant(),id);
            if (row.get("applied_at")!=null) throw Problem.conflict("EVENT_REVIEW_ALREADY_RECORDED");
            int inserted=db.run("""
                insert into reconciliation_reviews(tenant_id,event_id,actor_id,disposition,note)
                values(?,?,?,?,?) on conflict do nothing
                """,actor.tenant(),id,actor.user(),decision,note);
            if (inserted==1) db.audit(actor.tenant(),actor.user(),"EXECUTION_RECONCILED",id,Map.of("disposition",decision));
            else {
                var previous=db.one("select disposition,note from reconciliation_reviews where tenant_id=? and event_id=?",actor.tenant(),id);
                if (!decision.equals(previous.get("disposition")) || !note.equals(previous.get("note")))
                    throw Problem.conflict("EVENT_REVIEW_ALREADY_RECORDED");
            }
            return Map.of("disposition",decision);
        });
    }

    private Map<String,String> apply(Identity.Actor actor,UUID id,String note,JsonNode body) {
        UUID tenant=actor.tenant();
        var row=target(tenant,id);
        String fingerprint=db.hash(body);
        if (row.get("applied_at")!=null) {
            if (!fingerprint.equals(row.get("request_hash"))) throw Problem.conflict("EVENT_REVIEW_ALREADY_RECORDED");
            return Map.of("disposition","APPLIED");
        }
        if (!body.path("confirm_result").isBoolean() || !body.path("confirm_result").booleanValue())
            throw Problem.bad("RECONCILIATION_CONFIRM_REQUIRED");
        var payload=db.read(row.get("payload"));
        String reason=blocked(tenant,row,payload);
        if (reason!=null) throw Problem.conflict(reason);
        long version=Problem.integer(body,"delivery_version",1,Integer.MAX_VALUE);
        Operations.checkVersion(row.get("delivery_version"),Long.toString(version));
        Long paid=Imports.number(body,"cash_minor",100_000_000_000L);
        String method=Execution.paymentMethod(body);
        boolean requiresCash=cashRequired(row,payload);
        if (paid==null && requiresCash) throw Problem.bad("RECONCILIATION_CASH_REQUIRED");
        boolean delivered="DELIVERED".equals(payload.path("type").asText());
        boolean successful=delivered||"PICKED_UP".equals(payload.path("type").asText());
        if (!requiresCash && (paid!=null || body.hasNonNull("currency") || method!=null))
            throw Problem.bad("INVALID_RECONCILIATION_CASH");
        String currency=null;
        if (paid!=null && paid>0) {
            currency=Problem.text(body,"currency",3).toUpperCase(Locale.ROOT);
            if (!currency.matches("[A-Z]{3}")) throw Problem.bad("INVALID_CURRENCY");
        } else if (body.hasNonNull("currency") || method!=null) throw Problem.bad("INVALID_RECONCILIATION_CASH");
        String outcome=payload.path("type").asText().toLowerCase(Locale.ROOT);
        UUID stop=(UUID)row.get("stop_id"),delivery=(UUID)row.get("delivery_id");
        var attempt=new Execution.Attempt(Problem.id(payload,"attempt_id"),delivery,stop,id,
            OffsetDateTime.parse(payload.path("occurred_at").asText()).toInstant(),outcome,
            successful?null:Problem.text(payload,"reason",400));
        execution.recordAttempt(tenant,attempt,paid!=null&&paid>0?new Execution.Collected(paid,currency,actor.user(),method):null);
        if (successful) db.run("""
            update route_exceptions set resolved_at=clock_timestamp(),resolution='RECONCILED'
            where tenant_id=? and stop_id=? and resolved_at is null
            """,tenant,stop);
        db.run("""
            insert into reconciliation_applications(tenant_id,event_id,actor_id,note,request_hash,
                due_minor,due_currency,confirmed_cash_minor,confirmed_currency)
            values(?,?,?,?,?,?,?,?,?)
            """,tenant,id,actor.user(),note,fingerprint,row.get("due_minor"),row.get("due_currency"),paid,currency);
        db.audit(tenant,actor.user(),"EXECUTION_RESULT_APPLIED",id,Map.of("attempt_id",attempt.id(),"delivery_id",delivery,"outcome",outcome));
        return Map.of("disposition","APPLIED");
    }

    private Map<String,Object> target(UUID tenant,UUID id) {
        return db.one("""
            select e.payload,e.reason event_code,e.received_at,r.state route_state,r.loaded_at,s.id stop_id,
              s.active,s.returned_at,s.activity_type,
              exists (select 1 from delivery_attempts picked where picked.tenant_id=s.tenant_id and picked.stop_id=s.pickup_stop_id
                and picked.outcome='picked_up') has_pickup,s.address_snapshot address,d.id delivery_id,d.version delivery_version,d.source_primary_id,
              d.execution_state delivery_state,d.cod_minor due_minor,d.currency due_currency,
              w.disposition,w.note review_note,c.applied_at,c.note application_note,c.request_hash,
              c.confirmed_cash_minor,c.confirmed_currency,c.due_minor application_due_minor,c.due_currency application_due_currency,
              payment.payment_method confirmed_payment_method
            from execution_events e
            join route_versions r on (r.tenant_id,r.id)=(e.tenant_id,e.route_id)
            left join route_stops s on (s.tenant_id,s.route_id)=(e.tenant_id,e.route_id)
              and s.id::text=lower(e.payload->>'stop_id') and s.delivery_id::text=lower(e.payload->>'delivery_id')
            left join deliveries d on (d.tenant_id,d.id)=(s.tenant_id,s.delivery_id)
            left join reconciliation_reviews w on (w.tenant_id,w.event_id)=(e.tenant_id,e.event_id)
            left join reconciliation_applications c on (c.tenant_id,c.event_id)=(e.tenant_id,e.event_id)
            left join delivery_attempts a on (a.tenant_id,a.event_id)=(c.tenant_id,c.event_id)
            left join cash_transactions payment on (payment.tenant_id,payment.attempt_id)=(a.tenant_id,a.id) and payment.type='COLLECTED'
            where e.tenant_id=? and e.event_id=? and e.result='RECONCILE'
            """,tenant,id);
    }

    private String blocked(UUID tenant,Map<String,Object> row,JsonNode payload) {
        if (row.get("applied_at")!=null || (row.get("disposition")!=null && !"ESCALATED".equals(row.get("disposition"))))
            return "EVENT_REVIEW_ALREADY_RECORDED";
        String kind=payload.path("type").asText();
        if (!Set.of("DELIVERED","PICKED_UP","FAILED","RESCHEDULED").contains(kind))
            return "RECONCILIATION_NOT_AN_OUTCOME";
        if (row.get("stop_id")==null || !Boolean.TRUE.equals(row.get("active")) || row.get("returned_at")!=null
            || row.get("loaded_at")==null || row.get("source_primary_id")!=null
            || !Set.of("published","revision_required").contains(row.get("route_state")))
            return "RECONCILIATION_CUSTODY_CHANGED";
        if (("DELIVERED".equals(kind)&&"pickup".equals(row.get("activity_type")))
            || ("PICKED_UP".equals(kind)&&!"pickup".equals(row.get("activity_type"))))
            return "INVALID_ACTIVITY_OUTCOME";
        if ("DELIVERED".equals(kind)&&"dropoff".equals(row.get("activity_type"))&&!Boolean.TRUE.equals(row.get("has_pickup")))
            return "PICKUP_REQUIRED";
        UUID attempt;
        try {
            attempt=Problem.id(payload,"attempt_id");
            if (!Set.of("DELIVERED","PICKED_UP").contains(kind)) Problem.text(payload,"reason",400);
        }
        catch (Problem invalid) { return "RECONCILIATION_INVALID_ATTEMPT"; }
        if ("delivered".equals(row.get("delivery_state")) || db.optional("""
            select id from delivery_attempts where tenant_id=? and (stop_id=? or id=?) limit 1
            """,tenant,row.get("stop_id"),attempt).isPresent()) return "ATTEMPT_ALREADY_RECORDED";
        return null;
    }

    private static boolean cashRequired(Map<String,Object> row,JsonNode payload) {
        return "DELIVERED".equals(payload.path("type").asText()) &&
            ((row.get("due_minor") instanceof Number due && due.longValue()>0)
                || payload.hasNonNull("cash_minor") || payload.hasNonNull("payment_method"));
    }

    private Identity.Actor operator(Principal p,HttpServletRequest req) {
        var actor=identity.current(p,req);actor.require("OWNER","ADMIN","DISPATCHER");return actor;
    }
}
