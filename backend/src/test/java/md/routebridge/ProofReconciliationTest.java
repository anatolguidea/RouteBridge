package md.routebridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="RB_CRM_INTEGRATION_DB", matches="jdbc:postgresql:.+")
@SpringBootTest(properties={"spring.datasource.url=${RB_CRM_INTEGRATION_DB}","routebridge.demo=false","debug=false",
    "RB_PROOF_RECONCILIATION_CRON=-","RB_PROOF_RETENTION_CRON=-","RB_PROOF_ERASE_DELAY_MS=86400000"})
@DirtiesContext
final class ProofReconciliationTest {
    private static final byte[] BYTES={1,2,3,4,5,6,7,8};

    @Autowired Db db;
    @Autowired OpsMetrics metrics;
    @Autowired Identity identity;
    @Autowired ProofRetention retention;
    @Autowired Crm crm;
    @TempDir Path root;

    @Test void reconcilesInterruptedUploadsWithoutHidingRegisteredProofs() throws Exception {
        var storage=new ProofStorage(root.toString());
        var maintenance=new ProofReconciliation(db,storage,metrics);
        var before=maintenance.reconcile(Instant.now());
        var owner=loadingRoute();
        var other=loadingRoute();
        var orphan=UUID.randomUUID();
        var expired=proof(owner,false,false);
        var active=proof(owner,false,true);
        var held=proof(owner,true,false);
        var missing=proof(owner,true,false);
        var damaged=proof(owner,true,false);
        var sameLengthDamage=proof(owner,true,false);
        var erased=proof(owner,false,false);
        db.run("update proof_intents set retention_hold_at=now() where tenant_id=? and id=?",owner.tenant(),held);
        intent(other,orphan,true,false);

        var old=Instant.now().minus(Duration.ofHours(26));
        for (UUID id:new UUID[]{orphan,expired,active,held}) file(storage.path(owner.tenant(),id),old);
        file(storage.path(owner.tenant(),erased),old);
        storage.quarantine(owner.tenant(),erased);
        file(storage.path(owner.tenant(),erased),old);
        db.run("update proof_intents set erase_requested_at=now(),erased_at=now() where tenant_id=? and id=?",owner.tenant(),erased);
        file(storage.path(other.tenant(),orphan),old);
        Files.write(storage.path(owner.tenant(),damaged),new byte[]{1});
        var altered=BYTES.clone();
        altered[0]^=1;
        Files.write(storage.path(owner.tenant(),sameLengthDamage),altered);
        var fresh=UUID.randomUUID();
        file(storage.path(owner.tenant(),fresh),Instant.now());
        var abandoned=storage.directory(owner.tenant()).resolve("upload-12.tmp");
        file(abandoned,old);
        var currentStage=storage.directory(owner.tenant()).resolve("upload-15.tmp");
        file(currentStage,Instant.now());
        var unknown=storage.path(UUID.randomUUID(),UUID.randomUUID());
        file(unknown,old);
        var link=storage.path(owner.tenant(),UUID.randomUUID());
        if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) Files.createSymbolicLink(link,unknown);

        var result=maintenance.reconcile(Instant.now());
        assertEquals(2,result.quarantined());
        assertEquals(1,result.stagingRemoved());
        assertEquals(1,result.residualErased());
        assertEquals(before.unavailable()+3,result.unavailable());
        assertEquals(before.errors(),result.errors());
        assertFalse(Files.exists(abandoned));
        assertTrue(Files.exists(currentStage));
        assertTrue(Files.exists(unknown));
        if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) assertTrue(Files.isSymbolicLink(link));
        for (UUID id:new UUID[]{fresh,active,held,damaged,sameLengthDamage}) assertTrue(Files.exists(storage.path(owner.tenant(),id)));
        assertTrue(Files.exists(storage.path(other.tenant(),orphan)));
        assertFalse(Files.exists(storage.path(owner.tenant(),erased)));
        assertFalse(Files.exists(quarantine(owner,erased)));
        assertArrayEquals(BYTES,quarantined(owner,orphan));
        assertArrayEquals(BYTES,quarantined(owner,expired));
        assertEquals(0,maintenance.reconcile(Instant.now()).quarantined());

        assertTrue(storage.store(owner.tenant(),expired,BYTES,true));
        assertFalse(storage.store(owner.tenant(),expired,BYTES,true));
        var expiredStage=storage.directory(owner.tenant()).resolve("upload-"+expired+"-46.tmp");
        file(expiredStage,Instant.now());
        storage.erase(owner.tenant(),expired);
        assertFalse(Files.exists(quarantine(owner,expired)));
        assertFalse(Files.exists(storage.path(owner.tenant(),expired)));
        assertFalse(Files.exists(expiredStage));
        assertTrue(storage.store(owner.tenant(),missing,BYTES,true));
        assertTrue(storage.store(owner.tenant(),damaged,BYTES,true));
        assertTrue(storage.store(owner.tenant(),sameLengthDamage,BYTES,true));
        assertEquals(before.unavailable(),maintenance.reconcile(Instant.now()).unavailable());
        maintenance.close();
    }

    @Test void rechecksTheDatabaseAfterWaitingForAnUploadTransaction() throws Exception {
        var storage=new ProofStorage(root.toString());
        var maintenance=new ProofReconciliation(db,storage,metrics);
        var fixture=loadingRoute();
        UUID id=proof(fixture,false,false);
        Path candidate=storage.path(fixture.tenant(),id);
        file(candidate,Instant.now().minus(Duration.ofHours(27)));
        var written=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var upload=pool.submit(()->db.locked(fixture.tenant(),()->{
                db.run("update proof_intents set sha256=?,uploaded_at=now() where tenant_id=? and id=?",
                    Db.sha(BYTES),fixture.tenant(),id);
                written.countDown();
                try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
                catch (InterruptedException error) { throw new AssertionError(error); }
                return null;
            }));
            try {
                assertTrue(written.await(5,TimeUnit.SECONDS));
                var scan=pool.submit(()->maintenance.reconcile(Instant.now()));
                assertThrows(TimeoutException.class,()->scan.get(150,TimeUnit.MILLISECONDS));
                release.countDown();
                upload.get(5,TimeUnit.SECONDS);
                assertEquals(0,scan.get(5,TimeUnit.SECONDS).quarantined());
            } finally { release.countDown(); }
        } finally { maintenance.close(); }
        assertArrayEquals(BYTES,Files.readAllBytes(candidate));
    }

    @Test
    @EnabledOnOs({OS.LINUX,OS.MAC})
    void anUploadWaitsForDurablePublicationAndCanRetryAfterASynchronizationFailure() throws Exception {
        var fixture=loadingRoute();
        var storage=spy(new ProofStorage(root.toString()));
        var endpoint=new Proofs(db,identity,storage,retention,crm);
        UUID id=UUID.randomUUID();
        var image=new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",image));
        byte[] original=image.toByteArray();
        String digest=Db.sha(original);
        var intent=db.tree(Map.of("proof_id",id.toString(),"loading_route_id",fixture.route().toString(),"kind","DOCUMENT",
            "media_type","image/png","size_bytes",original.length));
        assertEquals(201,endpoint.create(fixture.actor()::toString,uploadRequest(original),intent).getStatusCode().value());

        var directory=storage.directory(fixture.tenant());
        var path=storage.path(fixture.tenant(),id);
        doThrow(new IOException("Simulated directory sync failure")).doCallRealMethod().when(storage).synchronize(directory);
        var failed=assertThrows(Problem.class,()->endpoint.upload(fixture.actor()::toString,uploadRequest(original),id));
        assertEquals(503,failed.status);
        assertEquals("PROOF_STORAGE_UNAVAILABLE",failed.getMessage());
        var pending=proofState(fixture,id);
        assertNull(pending.get("sha256"));
        assertNull(pending.get("uploaded_at"));
        assertEquals(0L,pending.get("upload_audits"));
        assertArrayEquals(original,Files.readAllBytes(path));

        assertEquals(204,endpoint.upload(fixture.actor()::toString,uploadRequest(original),id).getStatusCode().value());
        var confirmed=proofState(fixture,id);
        assertEquals(digest,confirmed.get("sha256"));
        assertNotNull(confirmed.get("uploaded_at"));
        assertEquals(1L,confirmed.get("upload_audits"));
        assertArrayEquals(original,endpoint.download(fixture.actor()::toString,uploadRequest(original),id).getBody().getByteArray());

        byte[] altered=original.clone();
        altered[0]^=1;
        Files.write(path,altered);
        clearInvocations(storage);
        doThrow(new IOException("Simulated repair sync failure")).doCallRealMethod().when(storage).synchronize(directory);
        var failedRepair=assertThrows(Problem.class,()->endpoint.upload(fixture.actor()::toString,uploadRequest(original),id));
        assertEquals("PROOF_STORAGE_UNAVAILABLE",failedRepair.getMessage());
        assertArrayEquals(original,Files.readAllBytes(path));
        assertEquals(confirmed,proofState(fixture,id));
        assertEquals(204,endpoint.upload(fixture.actor()::toString,uploadRequest(original),id).getStatusCode().value());
        verify(storage,times(2)).synchronize(directory);
        assertEquals(confirmed,proofState(fixture,id));
    }

    @Test
    @EnabledOnOs({OS.LINUX,OS.MAC})
    void erasureWaitsForDirectorySynchronizationEvenAfterAllCopiesAreAbsent() throws Exception {
        var fixture=loadingRoute();
        var other=loadingRoute();
        db.run("update memberships set role='OWNER' where tenant_id=? and user_id=?",fixture.tenant(),fixture.actor());
        var storage=spy(new ProofStorage(root.toString()));
        var worker=new ProofRetention(db,storage,crm);
        var endpoint=new Proofs(db,identity,storage,worker,crm);
        UUID id=proof(fixture,true,false);
        intent(other,id,true,false);
        var active=storage.path(fixture.tenant(),id);
        var unrelated=storage.path(other.tenant(),id);
        var directory=active.getParent();
        var stage=directory.resolve("upload-"+id+"-123.tmp");
        file(active,Instant.now());
        storage.quarantine(fixture.tenant(),id);
        file(active,Instant.now());
        file(stage,Instant.now());
        file(unrelated,Instant.now());
        var quarantine=quarantine(fixture,id);
        var quarantineTenant=quarantine.getParent();
        var body=db.tree(Map.of("reason","DATA_REQUEST"));
        assertEquals(202,endpoint.erase(fixture.actor()::toString,uploadRequest(BYTES),id,body).getStatusCode().value());
        assertEquals(404,assertThrows(Problem.class,()->endpoint.download(fixture.actor()::toString,uploadRequest(BYTES),id)).status);

        doThrow(new IOException("Simulated active directory sync failure")).doCallRealMethod().when(storage).synchronize(directory);
        worker.erasePending();
        assertErasureDeferred(fixture,id);
        assertFalse(Files.exists(active));
        assertFalse(Files.exists(stage));
        assertArrayEquals(BYTES,quarantined(fixture,id));

        db.run("update proof_intents set erase_retry_at=now() where tenant_id=? and id=?",fixture.tenant(),id);
        doThrow(new IOException("Simulated quarantine parent sync failure")).doCallRealMethod().when(storage).synchronize(quarantineTenant);
        worker.erasePending();
        assertErasureDeferred(fixture,id);
        assertFalse(Files.exists(quarantine));

        db.run("update proof_intents set erase_retry_at=now() where tenant_id=? and id=?",fixture.tenant(),id);
        worker.erasePending();
        var erased=erasureState(fixture,id);
        assertNotNull(erased.get("erased_at"));
        assertNull(erased.get("sha256"));
        assertEquals(1L,erased.get("erasure_audits"));
        worker.erasePending();
        assertEquals(erased,erasureState(fixture,id));
        verify(storage,times(3)).synchronize(directory);
        verify(storage,times(2)).synchronize(quarantineTenant);
        assertArrayEquals(BYTES,Files.readAllBytes(unrelated));
    }

    private void assertErasureDeferred(Fixture fixture,UUID id) {
        var state=erasureState(fixture,id);
        assertNull(state.get("erased_at"));
        assertEquals(Db.sha(BYTES),state.get("sha256"));
        assertEquals(true,state.get("deferred"));
        assertEquals(0L,state.get("erasure_audits"));
    }

    private Map<String,Object> erasureState(Fixture fixture,UUID id) {
        return db.one("""
            select p.erased_at,p.sha256,p.erase_retry_at>now()+interval '4 minutes' deferred,
              (select count(*) from audit_log a where a.tenant_id=p.tenant_id
                 and a.target_id=p.id and a.action='PROOF_ERASED') as erasure_audits
            from proof_intents p where p.tenant_id=? and p.id=?
            """,fixture.tenant(),id);
    }

    private Map<String,Object> proofState(Fixture fixture,UUID id) {
        return db.one("""
            select p.sha256,p.uploaded_at,(select count(*) from audit_log a where a.tenant_id=p.tenant_id
              and a.target_id=p.id and a.action='PROOF_UPLOADED') as upload_audits
            from proof_intents p where p.tenant_id=? and p.id=?
            """,fixture.tenant(),id);
    }

    private MockHttpServletRequest uploadRequest(byte[] content) {
        var request=new MockHttpServletRequest();
        request.getSession().setAttribute(Identity.AUTHENTICATED_AT,Instant.now());
        request.setContent(content);
        return request;
    }

    private void file(Path path,Instant modified) throws Exception {
        Files.createDirectories(path.getParent());
        Files.write(path,BYTES);
        Files.setLastModifiedTime(path,FileTime.from(modified));
    }

    private Path quarantine(Fixture fixture,UUID id) {
        return root.resolve(".quarantine").resolve(fixture.tenant().toString()).resolve(id.toString());
    }

    private byte[] quarantined(Fixture fixture,UUID id) throws Exception {
        try (var copies=Files.list(quarantine(fixture,id))) { return Files.readAllBytes(copies.findFirst().orElseThrow()); }
    }

    private record Fixture(UUID tenant,UUID actor,UUID route) {}

    private Fixture loadingRoute() {
        var fixture=new Fixture(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        UUID driver=UUID.randomUUID(),vehicle=UUID.randomUUID(),depot=UUID.randomUUID(),shift=UUID.randomUUID(),plan=UUID.randomUUID();
        return db.tx(()->{
            db.run("insert into tenants(id,name) values(?,'Proof registry QA')",fixture.tenant());
            db.run("insert into users(id,email,name,password_hash) values(?,?,'Proof registry QA','test')",
                fixture.actor(),fixture.actor()+"@qa.routebridge.local");
            db.run("insert into memberships(tenant_id,user_id,role) values(?,?,'DRIVER')",fixture.tenant(),fixture.actor());
            db.run("insert into drivers(tenant_id,id,user_id,name) values(?,?,?,'QA')",fixture.tenant(),driver,fixture.actor());
            db.run("""
                insert into vehicles(tenant_id,id,name,plate,capacity_grams,fixed_cost_minor,cost_per_km_minor,cost_per_min_minor)
                values(?,?,'QA','QA',10000,0,0,0)
                """,fixture.tenant(),vehicle);
            db.run("""
                insert into depots(tenant_id,id,name,address,point,loading_seconds)
                values(?,?,'QA','QA',ST_SetSRID(ST_MakePoint(28.83,47.01),4326),0)
                """,fixture.tenant(),depot);
            db.run("""
                insert into shifts(tenant_id,id,shift_date,driver_id,vehicle_id,start_time,end_time)
                values(?,?,current_date,?,?,'08:00','18:00')
                """,fixture.tenant(),shift,driver,vehicle);
            db.run("""
                insert into jobs(tenant_id,id,kind,dedupe_key,request_hash,state,payload) values(?,?,'PLAN','qa','qa','DONE','{}')
                """,fixture.tenant(),plan);
            db.run("""
                insert into planning_jobs(tenant_id,id,plan_date,depot_id,input_hash,snapshot) values(?,?,current_date,?,'qa','{}')
                """,fixture.tenant(),plan,depot);
            db.run("""
                insert into route_versions(tenant_id,id,plan_id,shift_id,route_date,driver_id,vehicle_id,series_id,estimate,loaded_at)
                values(?,?,?,?,current_date,?,?,?,'{}',now())
                """,fixture.tenant(),fixture.route(),plan,shift,driver,vehicle,fixture.route());
            return fixture;
        });
    }

    private UUID proof(Fixture fixture,boolean uploaded,boolean active) {
        UUID id=UUID.randomUUID();
        intent(fixture,id,uploaded,active);
        return id;
    }

    private void intent(Fixture fixture,UUID id,boolean uploaded,boolean active) {
        db.run("""
            insert into proof_intents(tenant_id,id,loading_route_id,actor_id,kind,media_type,size_bytes,sha256,expires_at,uploaded_at)
            values(?,?,?,?,'DOCUMENT','image/png',?,?,now()+(?*interval '1 hour'),case when ? then now() end)
            """,fixture.tenant(),id,fixture.route(),fixture.actor(),BYTES.length,uploaded?Db.sha(BYTES):null,active?1:-1,uploaded);
    }
}
