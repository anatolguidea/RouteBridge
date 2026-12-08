package md.routebridge;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
final class ApiCredentials {
    record Access(UUID tenant, UUID connection) {}

    private final Db db;
    private final CrmTransport transport;

    ApiCredentials(Db db, CrmTransport transport) {
        this.db=db;
        this.transport=transport;
    }

    Access authorize(String token) {
        if (!token.matches("[A-Za-z0-9_-]{43}")) throw Problem.denied();
        var row=db.optional("""
            select a.tenant_id,a.connection_id from api_credentials a join connections c
              on (c.tenant_id,c.id)=(a.tenant_id,a.connection_id)
            where a.key_hash=? and c.provider='API' and c.status<>'DISABLED' and a.revoked_at is null
              and (a.expires_at is null or a.expires_at>now())
            """,Db.sha(token)).orElseThrow(Problem::denied);
        return new Access((UUID)row.get("tenant_id"),(UUID)row.get("connection_id"));
    }

    void insert(UUID tenant,UUID connection,int generation,String hash) {
        db.run("insert into api_credentials(tenant_id,connection_id,generation,key_hash) values(?,?,?,?)",
            tenant,connection,generation,hash);
    }

    List<Map<String,Object>> list(UUID tenant,UUID connection) {
        requireConnection(tenant,connection);
        return db.rows("""
            select generation,created_at,expires_at,revoked_at,
              revoked_at is null and (expires_at is null or expires_at>now()) active
            from api_credentials where tenant_id=? and connection_id=? order by generation desc
            """,tenant,connection);
    }

    Map<String,Object> rotate(UUID tenant,UUID actor,UUID connection,int graceMinutes) {
        String token=transport.secret(), hash=Db.sha(token);
        return db.locked(tenant,()->{
            requireConnection(tenant,connection);
            int latest=((Number)db.one("""
                select coalesce(max(generation),0) latest from api_credentials where tenant_id=? and connection_id=?
                """,tenant,connection).get("latest")).intValue();
            db.run("""
                update api_credentials set revoked_at=now() where tenant_id=? and connection_id=? and generation<? and revoked_at is null
                """,tenant,connection,latest);
            db.run("""
                update api_credentials set expires_at=least(coalesce(expires_at,'infinity'),now()+make_interval(mins=>?))
                where tenant_id=? and connection_id=? and generation=? and revoked_at is null
                """,graceMinutes,tenant,connection,latest);
            insert(tenant,connection,latest+1,hash);
            db.run("update connections set key_hash=? where tenant_id=? and id=?",hash,tenant,connection);
            db.audit(tenant,actor,"API_CREDENTIAL_ROTATED",connection,Map.of("generation",latest+1,"grace_minutes",graceMinutes));
            return Map.of("id",connection,"generation",latest+1,"api_key",token);
        });
    }

    void revoke(UUID tenant,UUID actor,UUID connection,int generation) {
        db.locked(tenant,()->{
            requireConnection(tenant,connection);
            var key=db.one("select key_hash,revoked_at from api_credentials where tenant_id=? and connection_id=? and generation=?",
                tenant,connection,generation);
            if (key.get("revoked_at")==null) {
                db.run("update api_credentials set revoked_at=now() where tenant_id=? and connection_id=? and generation=?",
                    tenant,connection,generation);
                db.run("update connections set key_hash=null where tenant_id=? and id=? and key_hash=?",
                    tenant,connection,key.get("key_hash"));
                db.audit(tenant,actor,"API_CREDENTIAL_REVOKED",connection,Map.of("generation",generation));
            }
            return null;
        });
    }

    private void requireConnection(UUID tenant, UUID id) {
        db.one("select id from connections where tenant_id=? and id=? and provider='API' and status<>'DISABLED'",tenant,id);
    }
}
