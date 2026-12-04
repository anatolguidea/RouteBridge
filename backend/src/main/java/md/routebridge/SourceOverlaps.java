package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/v1/deliveries")
final class SourceOverlaps {
    private static final int MAX_REVIEW=30;
    private static final String DETAILS="""
        d.id,d.version,d.delivery_date,d.delivery_key,d.source_primary_id,
        d.eligibility_state,d.execution_state,d.window_start,d.window_end,d.weight_grams,d.cod_minor,d.currency,
        o.external_id,c.id source_id,c.name source,a.raw_text,a.source_match_key,
        (d.execution_state='pending' and not exists(select 1 from route_stops s
            join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
            where (s.tenant_id,s.delivery_id)=(d.tenant_id,d.id)
              and (s.active or (r.loaded_at is not null and s.returned_at is null)))
            and not exists(select 1 from delivery_attempts x where (x.tenant_id,x.delivery_id)=(d.tenant_id,d.id))
            and not exists(select 1 from deliveries child where (child.tenant_id,child.source_primary_id)=(d.tenant_id,d.id))) can_link
        """;
    private static final String DELIVERY="""
        from deliveries d join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
        join connections c on (c.tenant_id,c.id)=(o.tenant_id,o.connection_id)
        join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
        """;
    private final Db db;
    private final Identity identity;

    SourceOverlaps(Db db,Identity identity) { this.db=db;this.identity=identity; }

    @GetMapping("/source-matches") ResponseEntity<Map<String,?>> day(Principal p,HttpServletRequest request,
        @RequestParam String date) {
        var actor=operator(p,request);
        LocalDate day=Problem.date(date);
        var rows=db.rows("""
            select d.id,o.external_id,c.name source,a.raw_text
            """+DELIVERY+"""
            where d.tenant_id=? and d.delivery_date=? and d.source_primary_id is null
              and d.execution_state='pending' and d.eligibility_state in ('ready','blocked')
              and exists(select 1 from orders peer join deliveries next on (next.tenant_id,next.order_id)=(peer.tenant_id,peer.id)
                where peer.tenant_id=d.tenant_id and peer.external_id=o.external_id and peer.connection_id<>o.connection_id
                and next.delivery_key=d.delivery_key and next.source_primary_id is null
                and next.eligibility_state in ('ready','blocked')
                and not exists(select 1 from distinct_delivery_sources x where x.tenant_id=d.tenant_id
                    and (x.first_id,x.second_id)=(least(d.id,next.id),greatest(d.id,next.id))))
            order by o.external_id,c.name,d.id limit ?
            """,actor.tenant(),day,MAX_REVIEW+1);
        return privateResponse(Map.of("items",page(rows),"more",rows.size()>MAX_REVIEW));
    }

    @GetMapping("/{id}/source-matches") ResponseEntity<Map<String,?>> get(Principal p,HttpServletRequest request,
        @PathVariable UUID id,@RequestParam(name="external_id",required=false) String external,
        @RequestParam(name="include_reviewed",defaultValue="false") boolean reviewed) {
        var actor=operator(p,request);
        if (external!=null && (external.isBlank() || external.length()>150)) throw Problem.bad("INVALID_EXTERNAL_ID");
        return privateResponse(db.snapshot(()->matches(actor.tenant(),id,external,reviewed)));
    }

    private Map<String,?> matches(UUID tenant,UUID id,String external,boolean reviewed) {
        var ref=delivery(tenant,id);
        var result=new LinkedHashMap<String,Object>();
        result.put("reference",ref);
        if (ref.get("source_primary_id") instanceof UUID primary) {
            result.put("primary",delivery(tenant,primary));
            result.put("items",List.of());result.put("more",false);
            return result;
        }
        var rows=db.rows("""
            with reference as (
                select d.tenant_id,d.id,d.delivery_date,d.delivery_key,o.external_id,c.id source_id,a.source_match_key
                """+DELIVERY+"where d.tenant_id=? and d.id=? ) select "+DETAILS+"""
                ,coalesce(d.source_primary_id=r.id,false) linked,x.first_id is not null reviewed_distinct,
                (o.external_id=r.external_id and d.delivery_key=r.delivery_key) same_id,
                (d.delivery_date=r.delivery_date and a.source_match_key=r.source_match_key and length(r.source_match_key)>=5) same_address
                """+DELIVERY+"""
                join reference r on r.tenant_id=d.tenant_id
                left join distinct_delivery_sources x on x.tenant_id=d.tenant_id
                  and (x.first_id,x.second_id)=(least(d.id,r.id),greatest(d.id,r.id))
                where d.id<>r.id and c.id<>r.source_id and (d.source_primary_id=r.id or (d.source_primary_id is null
                  and (? or x.first_id is null)
                  and ((cast(? as text) is not null and o.external_id=?) or
                       (cast(? as text) is null and ((o.external_id=r.external_id and d.delivery_key=r.delivery_key)
                        or (d.delivery_date=r.delivery_date and a.source_match_key=r.source_match_key and length(r.source_match_key)>=5))))))
                order by (d.source_primary_id is not null) desc,same_id desc,same_address desc,d.delivery_date desc,d.id limit ?
                """,tenant,id,reviewed,external,external,external,MAX_REVIEW+1);
        rows.forEach(SourceOverlaps::publicFields);
        result.put("items",page(rows));result.put("more",rows.size()>MAX_REVIEW);
        return result;
    }

    @PostMapping("/{id}/source-matches") ResponseEntity<Void> decide(Principal p,HttpServletRequest request,
        @PathVariable UUID id,@RequestBody JsonNode body) {
        var actor=operator(p,request);
        UUID candidate=Problem.id(body,"candidate_id");
        String choice=Problem.text(body,"decision",24);
        String refVersion=Long.toString(Problem.integer(body,"reference_version",1,Integer.MAX_VALUE));
        String candidateVersion=Long.toString(Problem.integer(body,"candidate_version",1,Integer.MAX_VALUE));
        if (id.equals(candidate)) throw Problem.bad("INVALID_SOURCE_PAIR");
        db.locked(actor.tenant(),()->{
            var ref=delivery(actor.tenant(),id);
            var peer=delivery(actor.tenant(),candidate);
            Operations.checkVersion(ref.get("version"),refVersion);
            Operations.checkVersion(peer.get("version"),candidateVersion);
            if (Objects.equals(ref.get("source_id"),peer.get("source_id"))) throw Problem.conflict("SOURCE_PAIR_SAME_CONNECTION");
            switch (choice) {
                case "KEEP_REFERENCE" -> link(actor,ref,peer);
                case "KEEP_CANDIDATE" -> link(actor,peer,ref);
                case "UNLINK" -> unlink(actor,ref,peer);
                case "DISTINCT", "REOPEN" -> distinct(actor,ref,peer,choice.equals("DISTINCT"));
                default -> throw Problem.bad("INVALID_SOURCE_DECISION");
            }
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    private void link(Identity.Actor actor,Map<String,Object> primary,Map<String,Object> secondary) {
        UUID primaryId=(UUID)primary.get("id"),secondaryId=(UUID)secondary.get("id");
        if (primaryId.equals(secondary.get("source_primary_id"))) return;
        requireUnlinked(primary,secondary);
        if (!Boolean.TRUE.equals(secondary.get("can_link"))) throw Problem.conflict("SOURCE_DELIVERY_IN_USE");
        if (db.optional("""
            select first_id from distinct_delivery_sources where tenant_id=? and
                (first_id,second_id)=(least(?::uuid,?::uuid),greatest(?::uuid,?::uuid))
            """,actor.tenant(),primaryId,secondaryId,primaryId,secondaryId).isPresent())
            throw Problem.conflict("SOURCE_REVIEWED_DISTINCT");
        db.run("""
            update deliveries set source_primary_id=?,version=version+1,updated_at=clock_timestamp() where tenant_id=? and id=?
            """,primaryId,actor.tenant(),secondaryId);
        audit(actor,"DELIVERY_SOURCE_LINKED",primaryId,secondaryId,primaryId);
    }

    private void unlink(Identity.Actor actor,Map<String,Object> reference,Map<String,Object> peer) {
        UUID referenceId=(UUID)reference.get("id"),peerId=(UUID)peer.get("id");
        UUID primary,secondary;
        if (referenceId.equals(peer.get("source_primary_id"))) {primary=referenceId;secondary=peerId;}
        else if (peerId.equals(reference.get("source_primary_id"))) {primary=peerId;secondary=referenceId;}
        else throw Problem.conflict("SOURCE_LINK_CHANGED");
        db.run("""
            update deliveries set source_primary_id=null,version=version+1,updated_at=clock_timestamp() where tenant_id=? and id=?
            """,actor.tenant(),secondary);
        audit(actor,"DELIVERY_SOURCE_UNLINKED",primary,secondary,primary);
    }

    private void distinct(Identity.Actor actor,Map<String,Object> reference,Map<String,Object> peer,boolean distinct) {
        requireUnlinked(reference,peer);
        UUID a=(UUID)reference.get("id"),b=(UUID)peer.get("id");
        int updated=distinct?db.run("""
            insert into distinct_delivery_sources(tenant_id,first_id,second_id)
            values (?,least(?::uuid,?::uuid),greatest(?::uuid,?::uuid)) on conflict do nothing
            """,actor.tenant(),a,b,a,b):deleteDistinct(actor.tenant(),a,b);
        if (updated>0) audit(actor,distinct?"DELIVERY_SOURCE_DISTINCT":"DELIVERY_SOURCE_REOPENED",a,b,null);
    }

    private int deleteDistinct(UUID tenant,UUID a,UUID b) {
        return db.run("""
            delete from distinct_delivery_sources where tenant_id=? and
              (first_id,second_id)=(least(?::uuid,?::uuid),greatest(?::uuid,?::uuid))
            """,tenant,a,b,a,b);
    }

    private static void requireUnlinked(Map<String,Object> a,Map<String,Object> b) {
        if (a.get("source_primary_id")!=null || b.get("source_primary_id")!=null) throw Problem.conflict("SOURCE_LINK_CHANGED");
    }

    private void audit(Identity.Actor actor,String action,UUID a,UUID b,UUID primary) {
        var first=db.json.createObjectNode().put("other_delivery_id",b.toString());
        var second=db.json.createObjectNode().put("other_delivery_id",a.toString());
        if (primary!=null) {first.put("primary_delivery_id",primary.toString());second.put("primary_delivery_id",primary.toString());}
        db.audit(actor.tenant(),actor.user(),action,a,first);
        db.audit(actor.tenant(),actor.user(),action,b,second);
    }

    private Map<String,Object> delivery(UUID tenant,UUID id) {
        var row=db.one("select "+DETAILS+DELIVERY+"where d.tenant_id=? and d.id=?",tenant,id);
        publicFields(row);
        return row;
    }

    private static void publicFields(Map<String,Object> row) {
        row.remove("source_match_key");
        if (row.get("source_primary_id")!=null) row.put("eligibility_state","excluded");
    }

    private static List<Map<String,Object>> page(List<Map<String,Object>> rows) {
        return rows.subList(0,Math.min(MAX_REVIEW,rows.size()));
    }

    private static ResponseEntity<Map<String,?>> privateResponse(Map<String,?> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private Identity.Actor operator(Principal p,HttpServletRequest request) {
        var actor=identity.current(p,request);actor.require("OWNER","ADMIN","DISPATCHER");return actor;
    }
}
