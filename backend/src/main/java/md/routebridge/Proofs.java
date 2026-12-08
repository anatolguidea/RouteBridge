package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.Principal;
import java.text.Normalizer;
import java.util.*;

@RestController
@RequestMapping("/v1/proofs")
final class Proofs {
    private static final int MAX_SIGNATURE_SIZE=1024*1024;
    private final Db db;
    private final Identity identity;
    private final ProofStorage storage;
    private final ProofRetention retention;
    private final Crm crm;

    private record Target(UUID attempt,UUID reconciliation,UUID loadingRoute,UUID loadingStop,UUID handoverStop) {
        Target {
            if (java.util.stream.Stream.of(attempt,reconciliation,loadingRoute,loadingStop,handoverStop).filter(Objects::nonNull).count()!=1)
                throw Problem.bad("INVALID_PROOF_CONTEXT");
        }
        static Target from(Map<String,Object> row) {
            return new Target((UUID)row.get("attempt_id"),(UUID)row.get("reconciliation_event_id"),(UUID)row.get("loading_route_id"),
                (UUID)row.get("loading_stop_id"),(UUID)row.get("handover_stop_id"));
        }
        UUID id() {return attempt!=null?attempt:reconciliation!=null?reconciliation:loadingRoute!=null?loadingRoute:loadingStop!=null?loadingStop:handoverStop;}
        String column() {return attempt!=null?"attempt_id":reconciliation!=null?"reconciliation_event_id":
            loadingRoute!=null?"loading_route_id":loadingStop!=null?"loading_stop_id":"handover_stop_id";}
        boolean accepts(String kind) {
            if (loadingRoute!=null) return kind.equals("DOCUMENT") || kind.equals("HANDOVER");
            if (loadingStop!=null) return kind.equals("DOCUMENT");
            return (handoverStop!=null)==kind.equals("HANDOVER");
        }
    }

    Proofs(Db db,Identity identity,ProofStorage storage,ProofRetention retention,Crm crm) {
        this.db=db;this.identity=identity;this.storage=storage;this.retention=retention;this.crm=crm;
    }

    @PostMapping("/upload-intents") ResponseEntity<?> create(Principal p,HttpServletRequest request,@RequestBody JsonNode body) {
        var actor=identity.current(p,request);
        actor.require("DRIVER");
        Target requested=new Target(body.hasNonNull("attempt_id")?Problem.id(body,"attempt_id"):null,
            body.hasNonNull("reconciliation_event_id")?Problem.id(body,"reconciliation_event_id"):null,
            body.hasNonNull("loading_route_id")?Problem.id(body,"loading_route_id"):null,
            body.hasNonNull("loading_stop_id")?Problem.id(body,"loading_stop_id"):null,
            body.hasNonNull("handover_stop_id")?Problem.id(body,"handover_stop_id"):null);
        UUID id=body.has("proof_id")?Problem.id(body,"proof_id"):UUID.randomUUID();
        String type=Problem.text(body,"media_type",40);
        String kind=Objects.requireNonNullElse(Problem.nullable(body,"kind",16),"PHOTO");
        if (!Set.of("PHOTO","SIGNATURE","RECEIPT","DOCUMENT","HANDOVER").contains(kind) || !requested.accepts(kind))
            throw Problem.bad("INVALID_PROOF_KIND");
        boolean signature=signed(kind);
        boolean named=Set.of("RECEIPT","HANDOVER").contains(kind);
        boolean loadingHandover=requested.loadingRoute()!=null && kind.equals("HANDOVER");
        String first=named?signerName(body,"signer_first_name"):null;
        String last=named?signerName(body,"signer_last_name"):null;
        if (first==null && (body.hasNonNull("signer_first_name") || body.hasNonNull("signer_last_name")))
            throw Problem.bad("INVALID_RECEIPT_SIGNER");
        String signerCommitment=body.has("signer_nonce")?signerCommitment(body,kind,first,last):null;
        if (!Set.of("image/jpeg","image/png").contains(type)) throw Problem.bad("INVALID_PROOF_TYPE");
        if (signature && !type.equals("image/png")) throw Problem.bad("INVALID_PROOF_TYPE");
        int size=(int)Problem.integer(body,"size_bytes",8,signature?MAX_SIGNATURE_SIZE:ProofStorage.MAX_BYTES);
        db.locked(actor.tenant(),()->{
            Target target=canonical(actor.tenant(),requested);
            String outcome=outcome(target,actor.tenant(),actor.user());
            if (loadingHandover && db.optional("select id from route_stops where tenant_id=? and route_id=? and activity_type='delivery' limit 1",
                actor.tenant(),target.loadingRoute()).isEmpty()) throw Problem.conflict("LOADING_HANDOVER_NO_CARGO");
            verifyDeclared(actor.tenant(),target,id,kind,null,signerCommitment);
            if (signature && !loadingHandover && !Set.of("delivered","picked_up","returned").contains(outcome))
                throw Problem.conflict("SIGNATURE_REQUIRES_DELIVERY");
            var previous=db.optional("""
                select attempt_id,reconciliation_event_id,loading_route_id,loading_stop_id,handover_stop_id,signer_first_name,signer_last_name,
                    actor_id,kind,media_type,size_bytes,sha256,erase_requested_at,expires_at>now() valid
                from proof_intents where tenant_id=? and id=?
                """,actor.tenant(),id);
            if (previous.isPresent()) {
                var row=previous.get();
                if (!actor.user().equals(row.get("actor_id")) || !target.equals(Target.from(row))
                    || !kind.equals(row.get("kind")) || !type.equals(row.get("media_type"))
                    || size!=((Number)row.get("size_bytes")).intValue()) throw Problem.conflict("PROOF_ID_REUSED");
                requireAvailable(row);
                if (!Objects.equals(first,row.get("signer_first_name")) || !Objects.equals(last,row.get("signer_last_name")))
                    throw Problem.conflict("PROOF_ID_REUSED");
                if (row.get("sha256")!=null || Boolean.TRUE.equals(row.get("valid"))) return null;
            }
            long intents=((Number)db.one("""
                select count(*) total from proof_intents where tenant_id=? and
                """+target.column()+"""
                =? and erase_requested_at is null
                and (not ? or kind=?)
                and (sha256 is not null or expires_at>now())
                """,actor.tenant(),target.id(),target.loadingRoute()!=null,kind).get("total")).longValue();
            if (loadingHandover && intents>0) throw Problem.conflict("LOADING_HANDOVER_EXISTS");
            if (intents>=4) throw Problem.conflict("PROOF_LIMIT");
            String signerRole=switch (kind) {
                case "HANDOVER" -> loadingHandover?"warehouse_sender":"warehouse_receiver";
                case "RECEIPT" -> outcome.equals("picked_up")?"pickup_sender":null;
                default -> null;
            };
            if (previous.isPresent()) db.run("""
                update proof_intents set expires_at=now()+interval '10 minutes' where tenant_id=? and id=?
                """,actor.tenant(),id);
            else db.run("""
                insert into proof_intents(tenant_id,id,attempt_id,reconciliation_event_id,loading_route_id,loading_stop_id,handover_stop_id,actor_id,kind,media_type,size_bytes,
                    signer_first_name,signer_last_name,signer_role,expires_at)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,now()+interval '10 minutes')
                """,actor.tenant(),id,target.attempt(),target.reconciliation(),target.loadingRoute(),target.loadingStop(),target.handoverStop(),actor.user(),kind,type,size,first,last,signerRole);
            return null;
        });
        return ResponseEntity.status(201).body(Map.of("proof_id",id,"upload_url","/v1/proofs/"+id+"/content","expires_in",600));
    }

    @PutMapping("/{id}/content") ResponseEntity<?> upload(Principal p,HttpServletRequest req,@PathVariable UUID id) throws IOException {
        var actor=identity.current(p,req);
        actor.require("DRIVER");
        var row=db.one("""
            select attempt_id,reconciliation_event_id,loading_route_id,loading_stop_id,handover_stop_id,kind,media_type,size_bytes,sha256,erase_requested_at,expires_at>now() valid from proof_intents
            where tenant_id=? and id=? and actor_id=?
            """,actor.tenant(),id,actor.user());
        outcome(Target.from(row),actor.tenant(),actor.user());
        requireActive(row);
        int size=((Number)row.get("size_bytes")).intValue();
        byte[] bytes=req.getInputStream().readNBytes(size+1);
        if (bytes.length!=size || !matches(bytes,row.get("media_type").toString())) throw Problem.bad("PROOF_BODY_MISMATCH");
        String hash=Db.sha(bytes);
        String kind=row.get("kind").toString();
        verifyDeclared(actor.tenant(),Target.from(row),id,kind,hash,null);
        if (row.get("sha256")==null) {
            if (signed(kind) && !markedSignature(bytes)) throw Problem.bad("INVALID_SIGNATURE_IMAGE");
            if (kind.equals("DOCUMENT") && !documentImage(bytes,row.get("media_type").toString()))
                throw Problem.bad("INVALID_DOCUMENT_IMAGE");
        }
        db.locked(actor.tenant(),()->{
            var intent=db.one("""
                select sha256,erase_requested_at,expires_at>now() valid from proof_intents where tenant_id=? and id=? and actor_id=?
                """,actor.tenant(),id,actor.user());
            requireActive(intent);
            if (intent.get("sha256")!=null) {
                if (!hash.equals(intent.get("sha256"))) throw Problem.conflict("PROOF_ALREADY_UPLOADED");
                try {
                    if (storage.store(actor.tenant(),id,bytes,true))
                        db.audit(actor.tenant(),actor.user(),"PROOF_BYTES_REPAIRED",id,Map.of("kind",kind));
                } catch (IOException error) { throw Problem.unavailable("PROOF_STORAGE_UNAVAILABLE"); }
                return null;
            }
            try { storage.store(actor.tenant(),id,bytes,false); }
            catch (IOException error) { throw Problem.unavailable("PROOF_STORAGE_UNAVAILABLE"); }
            db.run("update proof_intents set sha256=?,uploaded_at=clock_timestamp() where tenant_id=? and id=?",hash,actor.tenant(),id);
            db.audit(actor.tenant(),actor.user(),"PROOF_UPLOADED",id,Map.of("kind",kind));
            crm.evidenceChanged(actor.tenant(),List.of(id));
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping Map<String,?> list(Principal p,HttpServletRequest req,@RequestParam(required=false) UUID attempt_id,
        @RequestParam(required=false) UUID reconciliation_event_id,@RequestParam(required=false) UUID loading_route_id,
        @RequestParam(required=false) UUID loading_stop_id,@RequestParam(required=false) UUID handover_stop_id) {
        var actor=identity.current(p,req);
        var target=canonical(actor.tenant(),new Target(attempt_id,reconciliation_event_id,loading_route_id,loading_stop_id,handover_stop_id));
        if (actor.role().equals("DRIVER")) outcome(target,actor.tenant(),actor.user());
        else {
            actor.require("OWNER","ADMIN","DISPATCHER");
            if (target.attempt()==null) outcome(target,actor.tenant(),null);
        }
        return Map.of("items",db.rows("""
            select id,kind,media_type,size_bytes,signer_first_name,signer_last_name,signer_role,retention_hold_at is not null held from proof_intents
            where tenant_id=? and
            """+target.column()+"=? and sha256 is not null and erase_requested_at is null order by id",actor.tenant(),target.id()));
    }

    @GetMapping("/{id}/content") ResponseEntity<ByteArrayResource> download(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req);
        if (!actor.role().equals("DRIVER")) actor.require("OWNER","ADMIN","DISPATCHER");
        var row=db.one("""
            select attempt_id,reconciliation_event_id,loading_route_id,loading_stop_id,handover_stop_id,kind,media_type,size_bytes,sha256 from proof_intents
            where tenant_id=? and id=? and sha256 is not null and erase_requested_at is null
            """,actor.tenant(),id);
        if (actor.role().equals("DRIVER")) outcome(Target.from(row),actor.tenant(),actor.user());
        byte[] bytes;
        try {
            bytes=storage.readVerified(actor.tenant(),id,((Number)row.get("size_bytes")).intValue(),row.get("sha256").toString());
        } catch (IOException error) { throw Problem.unavailable("PROOF_STORAGE_UNAVAILABLE"); }
        var type=row.get("media_type").toString();
        String prefix=signed(row.get("kind").toString())?"signature-":"proof-";
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(type))
            .contentLength(bytes.length)
            .header("Content-Disposition","attachment; filename="+prefix+id+(type.endsWith("jpeg")?".jpg":".png"))
            .header("X-Content-Type-Options","nosniff").body(new ByteArrayResource(bytes));
    }

    @PutMapping("/{id}/retention-hold") Map<String,Boolean> hold(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestBody JsonNode body) {
        var actor=identity.current(p,req);
        actor.require("OWNER");
        return Map.of("held",retention.hold(actor,id,body));
    }

    @PostMapping("/{id}/erasure") ResponseEntity<Map<String,Boolean>> erase(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestBody JsonNode body) {
        var actor=identity.current(p,req);
        actor.require("OWNER");
        retention.requestErasure(actor,id,body);
        return ResponseEntity.accepted().body(Map.of("queued",true));
    }

    private String outcome(Target target,UUID tenant,UUID user) {
        if (target.loadingRoute()!=null) {
            db.one("""
                select r.id from route_versions r join drivers d on (d.tenant_id,d.id)=(r.tenant_id,r.driver_id)
                where r.tenant_id=? and r.id=? and r.loaded_at is not null and (cast(? as uuid) is null or d.user_id=?)
                """,tenant,target.loadingRoute(),user,user);
            return "loaded";
        }
        if (target.loadingStop()!=null||target.handoverStop()!=null) {
            db.one("""
                select s.id from route_stops s join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
                  join drivers d on (d.tenant_id,d.id)=(r.tenant_id,r.driver_id)
                where s.tenant_id=? and s.id=? and r.loaded_at is not null
                  and (cast(? as uuid) is null or s.returned_at is not null)
                  and (cast(? as uuid) is null or d.user_id=?)
                """,tenant,target.id(),target.handoverStop(),user,user);
            return target.handoverStop()!=null?"returned":"loaded";
        }
        if (target.attempt()!=null) return db.one("""
            select a.outcome from delivery_attempts a join execution_events e on (e.tenant_id,e.event_id)=(a.tenant_id,a.event_id)
            where a.tenant_id=? and a.id=? and e.user_id=?
            """,tenant,target.attempt(),user).get("outcome").toString();
        return db.one("""
            select lower(e.payload->>'type') outcome from execution_events e
            join route_stops s on (s.tenant_id,s.route_id)=(e.tenant_id,e.route_id)
                and s.id::text=lower(e.payload->>'stop_id') and s.delivery_id::text=lower(e.payload->>'delivery_id')
            where e.tenant_id=? and e.event_id=? and (cast(? as uuid) is null or e.user_id=?) and e.result='RECONCILE'
              and e.payload->>'type' in ('DELIVERED','PICKED_UP','FAILED','RESCHEDULED')
              and lower(e.payload->>'attempt_id') ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
            """,tenant,target.reconciliation(),user,user).get("outcome").toString();
    }

    private void verifyDeclared(UUID tenant,Target target,UUID id,String kind,String hash,String signerCommitment) {
        var declared=db.optional("""
            select event_id,kind,sha256,signer_commitment from confirmation_files where tenant_id=? and proof_id=?
            """,tenant,id);
        if (declared.isEmpty()) {
            if (signerCommitment!=null) throw Problem.conflict("PROOF_SIGNER_MISMATCH");
            return;
        }
        UUID event=target.reconciliation();
        if (target.attempt()!=null)
            event=(UUID)db.one("select event_id from delivery_attempts where tenant_id=? and id=?",tenant,target.attempt()).get("event_id");
        var file=declared.get();
        if (!Objects.equals(event,file.get("event_id")) || !kind.equals(file.get("kind"))) throw Problem.conflict("PROOF_ID_REUSED");
        if (hash!=null && !hash.equals(file.get("sha256"))) throw Problem.bad("PROOF_DIGEST_MISMATCH");
        if (hash==null && !Objects.equals(signerCommitment,file.get("signer_commitment")))
            throw Problem.conflict("PROOF_SIGNER_MISMATCH");
    }

    private static String signerCommitment(JsonNode body,String kind,String first,String last) {
        if (!kind.equals("RECEIPT")) throw Problem.bad("INVALID_PROOF_KIND");
        UUID nonce=Problem.id(body,"signer_nonce");
        if (nonce.version()!=4 || nonce.variant()!=2) throw Problem.bad("INVALID_SIGNER_NONCE");
        return Db.sha("routebridge-receipt-signer-v1\n"+nonce+"\n"+first+"\n"+last);
    }

    private Target canonical(UUID tenant,Target target) {
        if (target.attempt()==null) return target;
        return db.optional("""
            select c.event_id from delivery_attempts a join reconciliation_applications c
              on (c.tenant_id,c.event_id)=(a.tenant_id,a.event_id)
            where a.tenant_id=? and a.id=?
            """,tenant,target.attempt()).map(row->new Target(null,(UUID)row.get("event_id"),null,null,null)).orElse(target);
    }

    private static void requireActive(Map<String,Object> intent) {
        requireAvailable(intent);
        if (intent.get("sha256")==null && !Boolean.TRUE.equals(intent.get("valid")))
            throw new Problem(410,"UPLOAD_INTENT_EXPIRED",Map.of());
    }

    private static void requireAvailable(Map<String,Object> intent) {
        if (intent.get("erase_requested_at")!=null) throw new Problem(410,"PROOF_ERASURE_QUEUED",Map.of());
    }

    private static boolean signed(String kind) { return Set.of("SIGNATURE","RECEIPT","HANDOVER").contains(kind); }

    private static String signerName(JsonNode body,String key) {
        String value=Normalizer.normalize(Problem.text(body,key,80),Normalizer.Form.NFC);
        if (!value.matches("\\p{L}[\\p{L}\\p{M} .'’\\-]{0,79}")) throw Problem.bad("INVALID_RECEIPT_SIGNER");
        return value;
    }

    private static boolean documentImage(byte[] bytes,String type) {
        try (var input=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var reader=ImageIO.getImageReadersByFormatName(type.equals("image/png")?"png":"jpeg").next();
            try {
                reader.setInput(input,true,true);
                int width=reader.getWidth(0),height=reader.getHeight(0);
                if (width<1 || height<1 || width>10_000 || height>10_000 || (long)width*height>64_000_000) return false;
                var sample=reader.getDefaultReadParam();
                int step=Math.max(1,(Math.max(width,height)+1023)/1024);
                sample.setSourceSubsampling(step,step,0,0);
                return reader.read(0,sample)!=null;
            } finally { reader.dispose(); }
        } catch (IOException | RuntimeException error) { return false; }
    }

    private static boolean markedSignature(byte[] bytes) {
        try (var input=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var png=ImageIO.getImageReadersByFormatName("png").next();
            try {
                png.setInput(input,true,true);
                int width=png.getWidth(0),height=png.getHeight(0);
                if (width<1 || width>1024 || height<1 || height>512) return false;
                var image=png.read(0);
                for (int y=0;y<height;y++) {
                    for (int x=0;x<width;x++) {
                        int pixel=image.getRGB(x,y);
                        if ((pixel>>>24)>=64 && ((pixel>>16&255)<224 || (pixel>>8&255)<224 || (pixel&255)<224))
                            return true;
                    }
                }
                return false;
            } finally { png.dispose(); }
        } catch (IOException | IllegalArgumentException error) {
            return false;
        }
    }

    private boolean matches(byte[] bytes,String type) {
        if (type.equals("image/jpeg")) return bytes.length>=5 && bytes[0]==(byte)0xff && bytes[1]==(byte)0xd8
            && bytes[2]==(byte)0xff && bytes[bytes.length-2]==(byte)0xff && bytes[bytes.length-1]==(byte)0xd9;
        byte[] png={(byte)0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a};
        return Arrays.equals(png,0,png.length,bytes,0,png.length);
    }
}
