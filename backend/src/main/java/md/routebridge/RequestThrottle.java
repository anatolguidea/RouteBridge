package md.routebridge;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;

@Component
final class RequestThrottle {
    enum Scope {
        LOGIN(30), MFA(120), INVITE(120), CALLBACK(240), CSRF(240);

        final int limit;
        Scope(int limit) { this.limit=limit; }
    }

    private static final int SHARDS=64;
    private static final int KEYS_PER_SHARD=128;
    private static final int LOCK_NAMESPACE=76409;
    private record Key(Scope scope,int shard,String addressHash) {}

    private final Db db;
    RequestThrottle(Db db) { this.db=db; }

    int retryAfter(Scope scope,String address) {
        String hash=Db.sha(address==null?"unknown":address);
        var key=new Key(scope,Integer.parseInt(hash.substring(0,2),16)%SHARDS,hash);
        return db.tx(()->{
            var clock=db.one("""
                select date_trunc('minute',statement_timestamp()) window_start,
                  greatest(1,ceil(extract(epoch from date_trunc('minute',statement_timestamp())+interval '1 minute'-statement_timestamp())))::int retry
                """);
            var start=Timestamp.from(Db.instant(clock.get("window_start")));
            if (increment(key,start)) return 0;
            int retry=((Number)clock.get("retry")).intValue();
            if (atLimit(key,start)) return retry;

            // Serialize admission of new keys per shard. Existing keys update independently.
            db.rows("select pg_advisory_xact_lock(?,?)",LOCK_NAMESPACE,key.shard());
            if (increment(key,start)) return 0;
            if (atLimit(key,start)) return retry;
            long keys=((Number)db.one("select count(*) count from request_address_windows where window_start=? and shard=?",
                start,key.shard()).get("count")).longValue();
            if (keys>=KEYS_PER_SHARD) return retry;
            db.run("insert into request_address_windows(window_start,shard,scope,address_hash,used) values(?,?,?,?,1)",
                start,key.shard(),scope.name(),key.addressHash());
            return 0;
        });
    }

    private boolean increment(Key key,Timestamp start) {
        return db.run("""
            update request_address_windows set used=used+1 where window_start=? and shard=? and scope=? and address_hash=? and used<?
            """,start,key.shard(),key.scope().name(),key.addressHash(),key.scope().limit)==1;
    }

    private boolean atLimit(Key key,Timestamp start) {
        return db.optional("""
            select 1 from request_address_windows where window_start=? and shard=? and scope=? and address_hash=? and used>=?
            """,start,key.shard(),key.scope().name(),key.addressHash(),key.scope().limit).isPresent();
    }

    @Scheduled(cron="20 * * * * *",zone="UTC") void purge() {
        db.tx(()->{
            if (Boolean.TRUE.equals(db.one("select pg_try_advisory_xact_lock(?,?) locked",LOCK_NAMESPACE,SHARDS).get("locked")))
                db.run("delete from request_address_windows where window_start < date_trunc('minute',now())-interval '1 minute'");
            return null;
        });
    }
}
