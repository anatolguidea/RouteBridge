package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.security.Principal;
import java.util.*;

@RestController
@RequestMapping("/v1/proofs")
final class Proofs {
    private static final int MAX_SIZE=5*1024*1024;
    private static final int MAX_SIGNATURE_SIZE=1024*1024;
    private final Db db;
    private final Identity identity;
    private final ProofStorage storage;
    private final ProofRetention retention;

    private record Target(UUID attempt,UUID reconciliation) {
        Target {
            if ((attempt==null)==(reconciliation==null)) throw Problem.bad("INVALID_PROOF_CONTEXT");
        }
        static Target from(Map<String,Object> row) {
            return new Target((UUID)row.get("attempt_id"),(UUID)row.get("reconciliation_event_id"));
        }
        UUID id() {return attempt!=null?attempt:reconciliation;}
        String column() {return attempt!=null?"attempt_id":"reconciliation_event_id";}
    }

    Proofs(Db db,Identity identity,ProofStorage storage,ProofRetention retention) {
        this.db=db;this.identity=identity;this.storage=storage;this.retention=retention;
    }

    @PostMapping("/upload-intents") ResponseEntity<?> create(Principal p,HttpServletRequest request,@RequestBody JsonNode body) {
        var actor=identity.current(p,request);
        actor.require("DRIVER");
        Target requested=new Target(body.hasNonNull("attempt_id")?Problem.id(body,"attempt_id"):null,
                                    body.hasNonNull("reconciliation_event_id")?Problem.id(body,"reconciliation_event_id"):null);
        UUID id=body.has("proof_id")?Problem.id(body,"proof_id"):UUID.randomUUID();
        String type=Problem.text(body,"media_type",40);
        String kind=Objects.requireNonNullElse(Problem.nullable(body,"kind",16),"PHOTO");
        if (!Set.of("PHOTO","SIGNATURE").contains(kind)) throw Problem.bad("INVALID_PROOF_KIND");
        boolean signature=kind.equals("SIGNATURE");
        if (!Set.of("image/jpeg","image/png").contains(type)) throw Problem.bad("INVALID_PROOF_TYPE");
        if (signature && !type.equals("image/png")) throw Problem.bad("INVALID_PROOF_TYPE");
        int size=(int)Problem.integer(body,"size_bytes",8,signature?MAX_SIGNATURE_SIZE:MAX_SIZE);
        db.locked(actor.tenant(),()->{
            Target target=canonical(actor.tenant(),requested);
            String outcome=outcome(target,actor.tenant(),actor.user());
            if (signature && !outcome.equals("delivered")) throw Problem.conflict("SIGNATURE_REQUIRES_DELIVERY");
            var previous=db.optional("""
                select attempt_id,reconciliation_event_id,actor_id,kind,media_type,size_bytes,sha256,erase_requested_at,expires_at>now() valid
                from proof_intents where tenant_id=? and id=?
                """,actor.tenant(),id);
            if (previous.isPresent()) {
                var row=previous.get();
                if (!actor.user().equals(row.get("actor_id")) || !target.equals(Target.from(row))
                    || !kind.equals(row.get("kind")) || !type.equals(row.get("media_type"))
                    || size!=((Number)row.get("size_bytes")).intValue()) throw Problem.conflict("PROOF_ID_REUSED");
                requireAvailable(row);
                if (row.get("sha256")!=null || Boolean.TRUE.equals(row.get("valid"))) return null;
            }
            long intents=((Number)db.one("""
                select count(*) total from proof_intents where tenant_id=? and
                """+target.column()+"""
                =? and erase_requested_at is null
                and (sha256 is not null or expires_at>now())
                """,actor.tenant(),target.id()).get("total")).longValue();
            if (intents>=4) throw Problem.conflict("PROOF_LIMIT");
            if (previous.isPresent()) db.run("""
                update proof_intents set expires_at=now()+interval '10 minutes' where tenant_id=? and id=?
                """,actor.tenant(),id);
            else db.run("""
                insert into proof_intents(tenant_id,id,attempt_id,reconciliation_event_id,actor_id,kind,media_type,size_bytes,expires_at)
                values(?,?,?,?,?,?,?,?,now()+interval '10 minutes')
                """,actor.tenant(),id,target.attempt(),target.reconciliation(),actor.user(),kind,type,size);
            return null;
        });
        return ResponseEntity.status(201).body(Map.of("proof_id",id,"upload_url","/v1/proofs/"+id+"/content","expires_in",600));
    }

    @PutMapping("/{id}/content") ResponseEntity<?> upload(Principal p,HttpServletRequest req,@PathVariable UUID id) throws IOException {
        var actor=identity.current(p,req);
        actor.require("DRIVER");
        var row=db.one("""
            select attempt_id,reconciliation_event_id,kind,media_type,size_bytes,sha256,erase_requested_at,expires_at>now() valid from proof_intents
            where tenant_id=? and id=? and actor_id=?
            """,actor.tenant(),id,actor.user());
        outcome(Target.from(row),actor.tenant(),actor.user());
        requireActive(row);
        int size=((Number)row.get("size_bytes")).intValue();
        byte[] bytes=req.getInputStream().readNBytes(size+1);
        if (bytes.length!=size || !matches(bytes,row.get("media_type").toString())) throw Problem.bad("PROOF_BODY_MISMATCH");
        String hash=Db.sha(bytes);
        String kind=row.get("kind").toString();
        if (row.get("sha256")==null && kind.equals("SIGNATURE") && !markedSignature(bytes))
            throw Problem.bad("INVALID_SIGNATURE_IMAGE");
        db.locked(actor.tenant(),()->{
            var intent=db.one("""
                select sha256,erase_requested_at,expires_at>now() valid from proof_intents where tenant_id=? and id=? and actor_id=?
                """,actor.tenant(),id,actor.user());
            requireActive(intent);
            if (intent.get("sha256")!=null) {
                if (!hash.equals(intent.get("sha256"))) throw Problem.conflict("PROOF_ALREADY_UPLOADED");
                return null;
            }
            Path path=storage.path(actor.tenant(),id);
            try {
                Files.createDirectories(path.getParent());
                Path stage=Files.createTempFile(path.getParent(),"upload-", ".tmp");
                try {
                    Files.write(stage,bytes);
                    Files.move(stage,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(stage); }
            } catch (IOException error) { throw Problem.unavailable("PROOF_STORAGE_UNAVAILABLE"); }
            db.run("update proof_intents set sha256=?,uploaded_at=clock_timestamp() where tenant_id=? and id=?",hash,actor.tenant(),id);
            db.audit(actor.tenant(),actor.user(),"PROOF_UPLOADED",id,Map.of("kind",kind));
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping Map<String,?> list(Principal p,HttpServletRequest req,@RequestParam(required=false) UUID attempt_id,
        @RequestParam(required=false) UUID reconciliation_event_id) {
        var actor=identity.current(p,req);
        var target=canonical(actor.tenant(),new Target(attempt_id,reconciliation_event_id));
        if (actor.role().equals("DRIVER")) outcome(target,actor.tenant(),actor.user());
        else {
            actor.require("OWNER","ADMIN","DISPATCHER");
            if (target.reconciliation()!=null) outcome(target,actor.tenant(),null);
        }
        return Map.of("items",db.rows("""
            select id,kind,media_type,size_bytes,retention_hold_at is not null held from proof_intents
            where tenant_id=? and
            """+target.column()+"=? and sha256 is not null and erase_requested_at is null order by id",actor.tenant(),target.id()));
    }

    @GetMapping("/{id}/content") ResponseEntity<FileSystemResource> download(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req);
        if (!actor.role().equals("DRIVER")) actor.require("OWNER","ADMIN","DISPATCHER");
        var row=db.one("""
            select attempt_id,reconciliation_event_id,kind,media_type,size_bytes from proof_intents
            where tenant_id=? and id=? and sha256 is not null and erase_requested_at is null
            """,actor.tenant(),id);
        if (actor.role().equals("DRIVER")) outcome(Target.from(row),actor.tenant(),actor.user());
        var file=storage.path(actor.tenant(),id);
        if (!Files.isRegularFile(file)) throw Problem.unavailable("PROOF_STORAGE_UNAVAILABLE");
        var type=row.get("media_type").toString();
        String prefix="SIGNATURE".equals(row.get("kind"))?"signature-":"proof-";
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(type))
            .contentLength(((Number)row.get("size_bytes")).longValue())
            .header("Content-Disposition","attachment; filename="+prefix+id+(type.endsWith("jpeg")?".jpg":".png"))
            .header("X-Content-Type-Options","nosniff").body(new FileSystemResource(file));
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
        if (target.attempt()!=null) return db.one("""
            select a.outcome from delivery_attempts a join execution_events e on (e.tenant_id,e.event_id)=(a.tenant_id,a.event_id)
            where a.tenant_id=? and a.id=? and e.user_id=?
            """,tenant,target.attempt(),user).get("outcome").toString();
        return db.one("""
            select lower(e.payload->>'type') outcome from execution_events e
            join route_stops s on (s.tenant_id,s.route_id)=(e.tenant_id,e.route_id)
                and s.id::text=lower(e.payload->>'stop_id') and s.delivery_id::text=lower(e.payload->>'delivery_id')
            where e.tenant_id=? and e.event_id=? and (cast(? as uuid) is null or e.user_id=?) and e.result='RECONCILE'
              and e.payload->>'type' in ('DELIVERED','FAILED','RESCHEDULED')
              and lower(e.payload->>'attempt_id') ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
            """,tenant,target.reconciliation(),user,user).get("outcome").toString();
    }

    private Target canonical(UUID tenant,Target target) {
        if (target.attempt()==null) return target;
        return db.optional("""
            select c.event_id from delivery_attempts a join reconciliation_applications c
              on (c.tenant_id,c.event_id)=(a.tenant_id,a.event_id)
            where a.tenant_id=? and a.id=?
            """,tenant,target.attempt()).map(row->new Target(null,(UUID)row.get("event_id"))).orElse(target);
    }

    private static void requireActive(Map<String,Object> intent) {
        requireAvailable(intent);
        if (intent.get("sha256")==null && !Boolean.TRUE.equals(intent.get("valid")))
            throw new Problem(410,"UPLOAD_INTENT_EXPIRED",Map.of());
    }

    private static void requireAvailable(Map<String,Object> intent) {
        if (intent.get("erase_requested_at")!=null) throw new Problem(410,"PROOF_ERASURE_QUEUED",Map.of());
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
