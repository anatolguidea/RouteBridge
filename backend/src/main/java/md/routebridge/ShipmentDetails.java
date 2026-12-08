package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.net.URI;
import java.security.Principal;
import java.util.*;

/** Normalized commercial data belongs to a shipment, even when the order is split. */
final class ShipmentDetails {
    private ShipmentDetails() {}

    record Line(String id,String sku,String name,BigDecimal quantity,BigDecimal allocated,String unit,
                Long packages,Long weight,Long volume,JsonNode dimensions) {}
    record Normalized(ObjectNode metadata,List<Line> lines,String name,String phone,String instructions,String hash) {}

    static Normalized normalize(Db db,JsonNode input) {
        ObjectNode metadata=db.json.createObjectNode();
        var recipient=input.path("recipient");
        if (!recipient.isMissingNode() && !recipient.isObject()) throw Problem.bad("INVALID_RECIPIENT");
        String name=contact(recipient,"name",input,"contact_name",150);
        String phone=contact(recipient,"phone",input,"phone",48);
        String instructions=contact(recipient,"instructions",input,"instructions",500);
        if (recipient.isObject()) {
            var extra=metadata.putObject("recipient");
            put(extra,"company",Problem.nullable(recipient,"company",150));
            put(extra,"role",Problem.nullable(recipient,"role",80));
        }
        put(metadata,"order_number",Problem.nullable(input,"order_number",150));
        put(metadata,"source_url",sourceUrl(Problem.nullable(input,"source_url",600)));
        String category=Problem.nullable(input,"package_category",16);
        if (category!=null && !Set.of("standard","oversized").contains(category)) throw Problem.bad("INVALID_PACKAGE_CATEGORY");
        put(metadata,"package_category",category);
        String activity=Objects.requireNonNullElse(Problem.nullable(input,"activity_type",12),"delivery");
        String pickup=Problem.nullable(input,"pickup_delivery_key",120);
        if (!Set.of("delivery","pickup","dropoff").contains(activity) || "dropoff".equals(activity)!=(pickup!=null)
            || Objects.equals(pickup,input.path("delivery_key").textValue())) throw Problem.bad("INVALID_PICKUP_PAIR");
        if (!"delivery".equals(activity)) metadata.put("activity_type",activity);
        put(metadata,"pickup_delivery_key",pickup);
        if ("pickup".equals(activity) && (input.hasNonNull("cod") || input.path("requires_cod").asBoolean()))
            throw Problem.bad("PICKUP_COD_NOT_ALLOWED");
        JsonNode measured=dimensions(db,input.path("dimensions_mm"));
        if (measured!=null) metadata.set("dimensions_mm",measured);
        var lines=new ArrayList<Line>();
        var keys=new HashSet<String>();
        JsonNode items=input.path("items");
        if (!items.isMissingNode() && (!items.isArray() || items.size()>200)) throw Problem.bad("INVALID_ORDER_ITEMS");
        for (var item:items) {
            String key=Problem.text(item,"line_id",150);
            if (!keys.add(key)) throw Problem.bad("DUPLICATE_ORDER_LINE");
            String unit=Problem.text(item,"unit",30);
            if (!unit.matches("[\\p{L}\\p{N}][\\p{L}\\p{N}_. /-]{0,29}")) throw Problem.bad("INVALID_UNIT");
            BigDecimal quantity=decimal(item,"quantity");
            BigDecimal allocated=item.hasNonNull("allocated_quantity")?decimal(item,"allocated_quantity"):quantity;
            if (allocated.compareTo(quantity)>0) throw Problem.bad("INVALID_ALLOCATED_QUANTITY");
            lines.add(new Line(key,Problem.nullable(item,"sku",150),Problem.text(item,"name",250),quantity,allocated,unit,
                Imports.number(item,"package_count",1_000_000),Imports.number(item,"weight_grams",2_000_000_000L),
                Imports.number(item,"volume_cm3",2_000_000_000L),dimensions(db,item.path("dimensions_mm"))));
        }
        var content=db.json.createObjectNode();
        content.set("metadata",metadata);
        content.set("lines",db.tree(lines));
        put(content,"contact_name",name);put(content,"phone",phone);put(content,"instructions",instructions);
        return new Normalized(metadata,List.copyOf(lines),name,phone,instructions,db.hash(content));
    }

    static BigDecimal decimal(JsonNode item,String field) {
        JsonNode value=item.path(field);
        String token=value.isTextual()?value.textValue():value.isNumber()?value.decimalValue().toPlainString():"";
        if (!token.matches("[0-9]{1,12}(?:\\.[0-9]{1,6})?")) throw Problem.bad("INVALID_"+field.toUpperCase(Locale.ROOT));
        var number=new BigDecimal(token).stripTrailingZeros();
        if (number.signum()<=0) throw Problem.bad("INVALID_"+field.toUpperCase(Locale.ROOT));
        return number;
    }

    private static String contact(JsonNode recipient,String key,JsonNode input,String legacy,int max) {
        return recipient.has(key)?Problem.nullable(recipient,key,max):Problem.nullable(input,legacy,max);
    }

    private static void put(ObjectNode item,String key,String value) {
        if (value!=null) item.put(key,value);
    }

    private static JsonNode dimensions(Db db,JsonNode data) {
        if (data.isMissingNode() || data.isNull()) return null;
        if (!data.isObject()) throw Problem.bad("INVALID_DIMENSIONS");
        var result=db.json.createObjectNode();
        for (String field:List.of("length","width","height")) result.put(field,Problem.integer(data,field,1,30_000));
        return result;
    }

    private static String sourceUrl(String raw) {
        if (raw==null) return null;
        try {
            URI url=URI.create(raw);
            if ("https".equals(url.getScheme()) && url.getHost()!=null && url.getRawUserInfo()==null
                && url.getRawQuery()==null && url.getRawFragment()==null && url.getPort()<=65535) return url.toASCIIString();
        } catch (IllegalArgumentException invalid) {
            throw Problem.bad("INVALID_SOURCE_URL");
        }
        throw Problem.bad("INVALID_SOURCE_URL");
    }

    static void saveItems(Db db,UUID tenant,UUID delivery,List<Line> lines,boolean replace) {
        if (replace) db.run("delete from shipment_items where tenant_id=? and delivery_id=?",tenant,delivery);
        if (lines.isEmpty()) return;
        db.run("""
            insert into shipment_items(tenant_id,delivery_id,position,source_line_id,sku,name,quantity,allocated_quantity,unit,
              package_count,weight_grams,volume_cm3,dimensions_mm)
            select ?,?,position::int,item->>'id',item->>'sku',item->>'name',
              (item->>'quantity')::numeric,(item->>'allocated')::numeric,item->>'unit',
              (item->>'packages')::int,(item->>'weight')::bigint,(item->>'volume')::bigint,nullif(item->'dimensions','null'::jsonb)
            from jsonb_array_elements(cast(? as jsonb)) with ordinality lines(item,position)
            """,tenant,delivery,db.write(lines));
    }

    static void verifyAllocations(Db db,UUID tenant,JsonNode results) {
        var conflict=db.optional("""
            with affected as (
              select distinct d.order_id from jsonb_array_elements(cast(? as jsonb)) item
                join deliveries d on d.tenant_id=? and d.id=(item->>'delivery_id')::uuid
              where item->>'result' in ('created','updated','cancelled')
            )
            select i.source_line_id from affected a join deliveries d on d.tenant_id=? and d.order_id=a.order_id
              join shipment_items i on (i.tenant_id,i.delivery_id)=(d.tenant_id,d.id)
            where d.source_primary_id is null and d.eligibility_state not in ('cancelled','excluded')
              and coalesce(d.commercial->>'activity_type','delivery')<>'pickup'
            group by d.order_id,i.source_line_id
            having sum(i.allocated_quantity)>max(i.quantity) or min(i.quantity)<>max(i.quantity) or min(i.unit)<>max(i.unit)
            limit 1
            """,db.write(results),tenant,tenant);
        if (conflict.isPresent()) throw Problem.conflict("ORDER_ALLOCATION_INCONSISTENT");
    }

    static JsonNode current(Db db,UUID tenant,UUID delivery) {
        return db.read(db.one("""
            select (d.commercial - 'recipient') || jsonb_build_object('order_id',d.order_id,'external_id',o.external_id,
              'delivery_key',d.delivery_key,'cod_minor',d.cod_minor,'currency',d.currency,'provider',c.provider,'source',c.name,'commercial_hash',d.commercial_hash,
              'recipient',coalesce(d.commercial->'recipient','{}') || jsonb_build_object(
                'name',d.contact_name,'phone',d.phone,'instructions',d.instructions),
              'provenance',jsonb_build_object('connection_id',c.id,'source_record_id',rec.id,
                'revision',rec.source_revision,'mapping_version',rec.mapping_version,
                'data_revision',rec.field_provenance->>'source_revision','data_mapping_version',rec.field_provenance->'mapping_version',
                'fields',rec.field_provenance->'fields'),
              'items',coalesce((select jsonb_agg(jsonb_build_object('line_id',i.source_line_id,'sku',i.sku,'name',i.name,
                'quantity',trim_scale(i.quantity)::text,'allocated_quantity',trim_scale(i.allocated_quantity)::text,'unit',i.unit,
                'package_count',i.package_count,'weight_grams',i.weight_grams,'volume_cm3',i.volume_cm3,
                'dimensions_mm',i.dimensions_mm) order by i.position)
                from shipment_items i where (i.tenant_id,i.delivery_id)=(d.tenant_id,d.id)),'[]')) detail
            from deliveries d join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
              join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
              join connections c on (c.tenant_id,c.id)=(o.tenant_id,o.connection_id)
              join source_records rec on (rec.tenant_id,rec.id)=(d.tenant_id,d.source_record_id)
            where d.tenant_id=? and d.id=?
            """,tenant,delivery).get("detail"));
    }
}

@RestController
@RequestMapping("/v1/deliveries")
final class ShipmentDetailApi {
    private final Db db;
    private final Identity identity;
    ShipmentDetailApi(Db db,Identity identity) {this.db=db;this.identity=identity;}

    @GetMapping("/{id}/detail") Map<String,Object> detail(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        return db.snapshot(()->{
            var result=db.one("""
                select d.id,d.eligibility_state,d.execution_state,op.stage,op.custody,d.delivery_date,d.weight_grams,d.volume_cm3,d.cod_minor,d.currency,
                  a.raw_text,a.state address_state,a.components,
                  (select jsonb_build_object('stop_id',s.id,'route_id',r.id,'courier',driver.name,
                       'route_version',r.version,'loaded_at',r.loaded_at,'returned_at',s.returned_at,'commercial_snapshot',s.commercial_snapshot,
                       'attempt_id',a.id,'outcome',a.outcome,'documentation_status',doc.status,'documentation_exception',doc.exception)
                    from route_stops s join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
                      join drivers driver on (driver.tenant_id,driver.id)=(r.tenant_id,r.driver_id)
                      left join delivery_attempts a on (a.tenant_id,a.stop_id)=(s.tenant_id,s.id)
                      left join delivery_documentation doc on (doc.tenant_id,doc.event_id)=(a.tenant_id,a.event_id)
                    where (s.tenant_id,s.delivery_id)=(d.tenant_id,d.id) and r.state<>'withdrawn'
                    order by s.active desc,r.published_at desc,r.id limit 1) allocation
                from deliveries d join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
                join delivery_operation op on (op.tenant_id,op.id)=(d.tenant_id,d.id)
                where d.tenant_id=? and d.id=?
                """,actor.tenant(),id);
            result.put("commercial",ShipmentDetails.current(db,actor.tenant(),id));
            for (String field:List.of("allocation","components")) result.put(field,db.read(result.get(field)));
            return result;
        });
    }
}
