package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.BiFunction;

final class BitrixSale {
    static final String CANCELLED="SALE_CANCELLED";
    static final String SHIPMENT_CANCELLED="SALE_SHIPMENT_CANCELLED";
    static final String SHIPMENT_PROPERTY="ship_prop_";
    private static final int PAGE_SIZE=50;
    private static final int MAX_ITEMS=200;
    private static final int MAX_SHIPMENTS=20;
    private static final Set<String> ORDER_FIELDS=Set.of("accountNumber","dateInsert","dateUpdate","additionalInfo","userDescription");
    private final ObjectMapper json;
    private record Shipment(ObjectNode row,JsonNode allocated,String id,boolean cancelled) {}

    BitrixSale(ObjectMapper json) { this.json=json; }

    ObjectNode schema(List<JsonNode> properties,List<JsonNode> shipmentProperties) {
        var schema=json.createObjectNode();
        ORDER_FIELDS.stream().sorted().forEach(key->schema.putObject(key)
            .put("title",key).put("type",key.startsWith("date")?"datetime":"string").put("isReadOnly",true));
        addProperties(schema,properties,"prop_");
        addProperties(schema,shipmentProperties,SHIPMENT_PROPERTY);
        return schema;
    }

    private void addProperties(ObjectNode schema,List<JsonNode> properties,String prefix) {
        for (var property:properties) {
            String key=prefix+positiveId(property.path("id"));
            String name=property.path("name").asText("").strip();
            String type=property.path("type").asText("");
            if (!"Y".equals(property.path("active").asText()) || name.isBlank() || schema.has(key))
                throw Problem.unavailable("CRM_CATALOG_INVALID");
            if (!Set.of("STRING","NUMBER","Y/N","ENUM","DATE","ADDRESS").contains(type)) continue;
            schema.putObject(key).put("title",name).put("type",type.toLowerCase(Locale.ROOT))
                .put("isMultiple","Y".equals(property.path("multiple").asText())).put("isReadOnly",true);
        }
    }

    CrmProfile.Page page(BiFunction<String,Object,JsonNode> request,int cursor,Instant since,Instant through) {
        var filter=new LinkedHashMap<String,Object>();
        if (cursor>0) filter.put(">id",cursor);
        if (since!=null) {
            filter.put(">=dateUpdate",since.toString());
            filter.put("<=dateUpdate",through.toString());
        }
        var response=request.apply("sale.order.list",Map.of("select",List.of("id","statusId","canceled","dateUpdate","dateInsert"),
            "filter",filter,"order",Map.of("id","ASC"),"start",0));
        var rows=response.at("/result/orders");
        if (!rows.isArray() || rows.size()>PAGE_SIZE) throw Problem.unavailable("INVALID_BITRIX_PAGE");
        var orders=new ArrayList<JsonNode>();
        int last=cursor;
        for (var row:rows) {
            long id=Long.parseLong(positiveId(row.path("id")));
            if (id<=last || id>Integer.MAX_VALUE) throw Problem.unavailable("INVALID_BITRIX_CURSOR");
            last=(int)id;
            var order=header(row);
            if (since!=null) {
                Instant modified=updated(order);
                if (modified.isBefore(since) || modified.isAfter(through))
                    throw Problem.unavailable("INVALID_BITRIX_SALE_DELTA");
            }
            orders.add(order);
        }
        boolean hasNext=response.hasNonNull("next");
        if (hasNext && (!Integer.toString(PAGE_SIZE).equals(response.path("next").asText()) || rows.size()!=PAGE_SIZE)
            || !hasNext && response.path("total").asLong(0)>rows.size()) throw Problem.unavailable("INVALID_BITRIX_CURSOR");
        return new CrmProfile.Page(orders,hasNext?last:null);
    }

    ObjectNode order(JsonNode row,long expectedId) {
        var order=header(row);
        if (!order.path("id").asText().equals(Long.toString(expectedId))) throw Problem.unavailable("CRM_OBJECT_ID_MISMATCH");
        ORDER_FIELDS.forEach(key->{ if (row.hasNonNull(key)) order.set(key,row.get(key)); });
        var values=row.path("propertyValues");
        if (!values.isArray()) throw Problem.unavailable("INVALID_BITRIX_SALE_ORDER");
        for (var property:values) {
            String key="prop_"+positiveId(property.path("orderPropsId"));
            if (order.has(key)) throw Problem.unavailable("INVALID_BITRIX_SALE_ORDER");
            var value=property.path("value");
            if (!value.isMissingNode()) order.set(key,value);
        }
        order.set("basketItems",row.path("basketItems"));
        order.set("shipments",row.path("shipments"));
        return order;
    }

    ArrayNode lines(JsonNode order,JsonNode mapping) {
        var shipments=order.path("shipments");
        if (!shipments.isArray() || shipments.isEmpty()) throw Problem.bad("BITRIX_SALE_SHIPMENT_REQUIRED");
        if (shipments.size()!=1) throw Problem.bad("BITRIX_SALE_MULTIPLE_SHIPMENTS");
        var shipment=shipments.path(0);
        if (!order.path("id").asText().equals(shipment.path("orderId").asText())
            || !"N".equals(shipment.path("system").asText()) || !"N".equals(shipment.path("canceled").asText()))
            throw Problem.bad("BITRIX_SALE_SHIPMENT_INVALID");
        String shipmentId=shipmentLineId(shipment.path("id"));
        var quantities=amounts(shipment.path("shipmentItems"),shipmentId);
        var result=json.createArrayNode();
        for (var entry:basket(order).entrySet()) {
            BigDecimal assigned=quantities.remove(entry.getKey());
            if (assigned==null || assigned.compareTo(quantity(entry.getValue()))!=0) throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
            if (mapping.path("read_products").asBoolean()) addLine(result,entry.getValue(),assigned,mapping);
        }
        if (!quantities.isEmpty()) throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
        return result;
    }

    List<JsonNode> shipmentRows(JsonNode order,JsonNode mapping) {
        var shipments=order.path("shipments");
        if (!shipments.isArray() || shipments.isEmpty()) throw Problem.bad("BITRIX_SALE_SHIPMENT_REQUIRED");
        if (shipments.size()>MAX_SHIPMENTS) throw Problem.bad("BITRIX_SALE_SHIPMENT_LIMIT");
        var seen=new HashSet<String>();
        var scoped=new ArrayList<Shipment>();
        for (var shipment:shipments) {
            String shipmentId=shipmentLineId(shipment.path("id"));
            String cancelled=shipment.path("canceled").asText("");
            if (!seen.add(shipmentId) || !order.path("id").asText().equals(shipment.path("orderId").asText())
                || !"N".equals(shipment.path("system").asText()) || !Set.of("Y","N").contains(cancelled))
                throw Problem.bad("BITRIX_SALE_SHIPMENT_INVALID");
            var row=shipmentHeader(order,shipmentId);
            boolean isCancelled="Y".equals(cancelled);
            if (isCancelled) row.put("_shipment_cancelled",true);
            scoped.add(new Shipment(row,shipment.path("shipmentItems"),shipmentId,isCancelled));
        }
        var active=scoped.stream().filter(shipment->!shipment.cancelled()).toList();
        if (!active.isEmpty()) {
            try { allocate(order,mapping,scoped,active); }
            catch (Problem invalid) { for (var shipment:active) shipment.row().put("read_error",invalid.getMessage()); }
        }
        return scoped.stream().<JsonNode>map(Shipment::row).toList();
    }

    private void allocate(JsonNode order,JsonNode mapping,List<Shipment> shipments,List<Shipment> active) {
        if (shipments.size()>1) {
            var fields=mapping.path("fields");
            for (String field:List.of("weight_grams","volume_cm3","cod_minor")) {
                if (fields.has(field) && !fields.path(field).asText().startsWith(SHIPMENT_PROPERTY))
                    throw Problem.bad("BITRIX_SALE_SHIPMENT_MAPPING_REQUIRED");
            }
        }
        var basket=basket(order);
        var activeTotals=new HashMap<String,BigDecimal>();
        var cancelledAmounts=new HashMap<String,BigDecimal>();
        for (var shipment:shipments) if (shipment.cancelled() && shipment.allocated().isArray())
            amounts(shipment.allocated(),shipment.id()).forEach((key,value)->cancelledAmounts.merge(key,value,BigDecimal::add));
        for (var shipment:active) {
            var lines=json.createArrayNode();
            var assigned=amounts(shipment.allocated(),shipment.id());
            if (assigned.isEmpty()) throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
            for (var allocation:assigned.entrySet()) {
                var line=basket.get(allocation.getKey());
                if (line==null) throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
                activeTotals.merge(allocation.getKey(),allocation.getValue(),BigDecimal::add);
                if (mapping.path("read_products").asBoolean()) addLine(lines,line,allocation.getValue(),mapping);
            }
            shipment.row().set("_shipment_items",lines);
        }
        for (var entry:basket.entrySet()) {
            BigDecimal required=quantity(entry.getValue());
            BigDecimal allocated=activeTotals.getOrDefault(entry.getKey(),BigDecimal.ZERO);
            BigDecimal explicitlyCancelled=cancelledAmounts.getOrDefault(entry.getKey(),BigDecimal.ZERO);
            if (allocated.compareTo(required)>0 || allocated.add(explicitlyCancelled).compareTo(required)<0)
                throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
        }
    }

    private ObjectNode shipmentHeader(JsonNode order,String id) {
        var row=json.createObjectNode();
        order.fields().forEachRemaining(entry->{
            if (!Set.of("basketItems","shipments").contains(entry.getKey())) row.set(entry.getKey(),entry.getValue());
        });
        return row.put("_shipment_id",id);
    }

    private Map<String,JsonNode> basket(JsonNode order) {
        var basket=order.path("basketItems");
        if (!basket.isArray() || basket.isEmpty()) throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
        if (basket.size()>MAX_ITEMS) throw Problem.bad("CRM_PRODUCT_LIMIT");
        var items=new LinkedHashMap<String,JsonNode>();
        for (var line:basket) {
            if (!order.path("id").asText().equals(line.path("orderId").asText())
                || items.putIfAbsent(shipmentLineId(line.path("id")),line)!=null)
                throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
        }
        return items;
    }

    private Map<String,BigDecimal> amounts(JsonNode allocated,String shipmentId) {
        if (!allocated.isArray()) throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE");
        if (allocated.size()>MAX_ITEMS) throw Problem.bad("CRM_PRODUCT_LIMIT");
        var quantities=new TreeMap<String,BigDecimal>();
        var allocationIds=new HashSet<String>();
        for (var line:allocated) {
            if (!shipmentId.equals(line.path("orderDeliveryId").asText()) || !allocationIds.add(shipmentLineId(line.path("id"))))
                throw Problem.bad("BITRIX_SALE_SHIPMENT_INVALID");
            quantities.merge(shipmentLineId(line.path("basketId")),quantity(line),BigDecimal::add);
        }
        return quantities;
    }

    private void addLine(ArrayNode items,JsonNode line,BigDecimal assigned,JsonNode mapping) {
        String unit=line.path("measureName").asText("").strip();
        if (unit.isBlank()) unit=mapping.path("product_unit").asText("");
        BigDecimal total=quantity(line);
        var item=items.addObject().put("line_id",line.path("id").asText()).put("name",line.path("name").asText("").strip())
            .put("sku",line.path("productId").asText("")).put("quantity",total).put("unit",unit);
        if (assigned.compareTo(total)!=0) item.put("allocated_quantity",assigned);
    }

    private ObjectNode header(JsonNode row) {
        String id=positiveId(row.path("id"));
        String status=row.path("statusId").asText("");
        String cancelled=row.path("canceled").asText("");
        if (status.isBlank() || status.length()>100 || CANCELLED.equals(status) || !Set.of("Y","N").contains(cancelled))
            throw Problem.unavailable("INVALID_BITRIX_SALE_ORDER");
        var order=json.createObjectNode().put("id",id).put("categoryId","0").put("stageId","Y".equals(cancelled)?CANCELLED:status)
            .put("updatedTime",row.path("dateUpdate").asText(row.path("dateInsert").asText("")));
        updated(order);
        return order;
    }

    private static Instant updated(JsonNode order) {
        try { return Instant.parse(order.path("updatedTime").asText("")); }
        catch (DateTimeParseException invalid) { throw Problem.unavailable("INVALID_BITRIX_SALE_ORDER"); }
    }

    private static String positiveId(JsonNode raw) {
        String id=raw.asText("");
        if (!id.matches("[1-9][0-9]{0,17}")) throw Problem.unavailable("INVALID_BITRIX_SALE_ID");
        return id;
    }

    private static BigDecimal quantity(JsonNode row) {
        try { return ShipmentDetails.decimal(row,"quantity"); }
        catch (Problem invalid) { throw Problem.bad("BITRIX_SALE_ALLOCATION_INCOMPLETE"); }
    }

    private static String shipmentLineId(JsonNode value) {
        String id=value.asText("");
        if (!id.matches("[1-9][0-9]{0,17}")) throw Problem.bad("BITRIX_SALE_SHIPMENT_INVALID");
        return id;
    }
}
