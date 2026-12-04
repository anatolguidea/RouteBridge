package md.routebridge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Component
final class Bootstrap implements ApplicationRunner {
    private static final ZoneId CHISINAU=ZoneId.of("Europe/Chisinau");
    private static final String[] LOCATIONS={"Buiucani, Alba Iulia 75","Sectorul Buiucani, Ion Creangă 6",
        "Sectorul Buiucani, Vasile Lupu 12","Sculeni, Calea Ieșilor 11","Poșta Veche, Ceucari 5",
        "Rîșcani, Kiev 9","Sectorul Ciocana, Mircea cel Bătrân 13","Sectorul Ciocana, Ginta Latină 18",
        "Ciocana, Uzinelor 17","Botanica, Decebal 23","Botanica, Dacia 45","Botanica, Cuza Vodă 31",
        "Telecentru, Șoseaua Hîncești 42","Telecentru, Grenoble 106","Centru, Mihai Eminescu 39",
        "Centru, Columna 104","Rîșcani, Albișoara 80","Centru, Ismail 88","Sectorul Centru, Miorița 14"};
    private final Db db;
    private final Imports imports;
    private final PasswordEncoder encoder;
    private final boolean demo;
    private final String email,password,company;

    Bootstrap(Db db,Imports imports,PasswordEncoder encoder,@Value("${routebridge.demo}") boolean demo,
        @Value("${routebridge.bootstrap-email}") String email,@Value("${routebridge.bootstrap-password}") String password,
        @Value("${routebridge.bootstrap-company}") String company) {
        this.db=db;this.imports=imports;this.encoder=encoder;this.demo=demo;
        this.email=email.strip().toLowerCase(Locale.ROOT);this.password=password;this.company=company;
    }

    @Override public void run(ApplicationArguments args) {
        if (demo) seedDemo();
        if (!email.isBlank()) {
            if (password.length()<12 || password.getBytes(StandardCharsets.UTF_8).length>72 || company.isBlank())
                throw new IllegalStateException("Provide company and a bootstrap password between 12 characters and 72 UTF-8 bytes");
            UUID tenant=stable("tenant:"+email);
            db.locked(tenant,()->{
                if (db.optional("select id from tenants where id=?",tenant).isEmpty()) {
                    db.run("insert into tenants(id,name) values(?,?)",tenant,company);
                    createUser(tenant,email,company,password,"OWNER");
                }
                return null;
            });
        }
    }

    @org.springframework.scheduling.annotation.Scheduled(cron="0 3 0 * * *", zone="Europe/Chisinau")
    void seedDemo() {
        if (!demo) return;
        UUID tenant=stable("demo");
        db.locked(tenant,()->{
            boolean fresh=db.optional("select id from tenants where id=?",tenant).isEmpty();
            LocalDate day=LocalDate.now(CHISINAU);
            if (!fresh && db.optional("select id from shifts where tenant_id=? and shift_date=? limit 1",tenant,day).isPresent()) return null;
            UUID owner=stable("user:dispecer@demo.routebridge.local");
            if (fresh) {
            db.run("insert into tenants(id,name,demo) values(?,?,true)",tenant,"Logistică Chișinău");
            createUser(tenant,"dispecer@demo.routebridge.local","Ana Ceban","RouteBridge!Demo2026","OWNER");
            var depot=Roads.DEMO_POINTS.getFirst();
            db.run("""
                insert into depots(tenant_id,id,name,address,point,loading_seconds)
                values(?,?,?,?,ST_SetSRID(ST_MakePoint(?,?),4326),420)
                """,tenant,stable("depot"),"Depozit Chișinău","Str. Industriale, Chișinău",depot.lon(),depot.lat());
            }
            var names=List.of("Mihai Rusu","Irina Munteanu","Vlad Ciobanu");
            var vehicles=List.of("Ford Transit","Renault Kangoo","Dacia Dokker");
            var plates=List.of("RBT 101","RBT 204","RBT 308");
            for (int i=0;i<3;i++) {
                UUID driver=stable("driver"+i), vehicle=stable("vehicle"+i);
                if (fresh) {
                String driverEmail="curier"+(i+1)+"@demo.routebridge.local";
                UUID user=createUser(tenant,driverEmail,names.get(i),"RouteBridge!Demo2026","DRIVER");
                db.run("insert into drivers(tenant_id,id,user_id,name) values(?,?,?,?)",tenant,driver,user,names.get(i));
                db.run("""
                    insert into vehicles(tenant_id,id,name,plate,capacity_grams,fixed_cost_minor,cost_per_km_minor,cost_per_min_minor)
                    values(?,?,?,?,?,?,?,?)
                    """,tenant,vehicle,vehicles.get(i),plates.get(i),250_000-i*40_000L,8500-i*700,550+i*20,110);
                }
                db.run("""
                    insert into shifts(tenant_id,id,shift_date,vehicle_id,driver_id,start_time,end_time,break_start,break_seconds)
                    values(?,?,?,?,?,time '08:30',time '17:30',time '12:00',1800)
                    """,tenant,stable("shift"+day+":"+i),day,vehicle,driver);
            }
            UUID connection=imports.fileConnection(tenant);
            for (int i=0;i<LOCATIONS.length;i++) {
                var item=db.json.createObjectNode().put("source_record_id","RB-"+(1041+i)+(fresh?"":"-"+day.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE))).put("delivery_key","main")
                    .put("operation","upsert").put("mode","full_snapshot").put("source_status","ready_for_delivery")
                    .put("delivery_date",day.toString()).put("weight_grams",22_000+i*1_300L)
                    .put("contact_name",List.of("Nord Market","Urban Atelier","Casa Verde","Studio Liniar","Mold Retail","Artisan MD","Grup Nistru").get(i%7))
                    .put("phone","+3730000000"+(i%10)).put("service_seconds",420);
                item.putObject("address").put("country_code","MD").put("locality","Chișinău").put("raw_text",LOCATIONS[i]);
                item.putObject("window").put("start",i%3==0?"09:00":i%3==1?"10:00":"13:00").put("end",i%3==0?"12:00":i%3==1?"15:30":"17:00");
                if (i%4==0) item.putObject("cod").put("amount_minor",34_500+i*1_700).put("currency","MDL");
                var result=imports.apply(tenant,connection,"file",item,true,null,CHISINAU);
                if (!(result.get("delivery_id") instanceof UUID delivery)) throw new IllegalStateException("DEMO_FIXTURE_INVALID "+result.get("code"));
                if (i>=16) continue;
                var point=Roads.DEMO_POINTS.get(i+1);
                db.run("""
                    update addresses a set point=ST_SetSRID(ST_MakePoint(?,?),4326),state='confirmed_pin',confirmed_by=?,confirmed_at=now()
                     from deliveries d where (d.tenant_id,d.address_id)=(a.tenant_id,a.id) and d.tenant_id=? and d.id=?
                    """,point.lon(),point.lat(),owner,tenant,delivery);
                db.run("update deliveries set eligibility_state='ready',issues='[]' where tenant_id=? and id=?",tenant,delivery);
                db.run("""
                    update source_records s set classification='ready' from deliveries d
                    where (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id) and d.tenant_id=? and d.id=?
                    """,tenant,delivery);
            }
            return null;
        });
    }

    private UUID createUser(UUID tenant,String email,String name,String password,String role) {
        UUID id=stable("user:"+email);
        db.run("insert into users(id,email,name,password_hash) values(?,?,?,?)",id,email,name,encoder.encode(password));
        db.run("insert into memberships(tenant_id,user_id,role) values(?,?,?)",tenant,id,role);
        return id;
    }
    private UUID stable(String key) { return UUID.nameUUIDFromBytes(("routebridge:"+key).getBytes(StandardCharsets.UTF_8)); }
}
