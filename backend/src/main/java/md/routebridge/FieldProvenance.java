package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/** Locations and conversions for imported fields. Source values belong to the shipment, never to this metadata. */
final class FieldProvenance {
    static final String INTERNAL="_field_provenance";
    static final List<String> ITEM_FIELDS=List.of("line_id","sku","name","quantity","allocated_quantity","unit",
        "package_count","weight_grams","volume_cm3","dimensions_mm");
    private static final List<String> FIELDS=List.of("source_record_id","delivery_key","delivery_date","weight_grams","volume_cm3",
        "window_rule","service_seconds","required","source_status","order_number","source_url","package_category",
        "activity_type","pickup_delivery_key");
    private static final List<String> ADDRESS=List.of("raw_text","country_code","district","locality","street","house_number",
        "building","entrance","floor","apartment");
    private static final List<String> RECIPIENT=List.of("name","phone","instructions","company","role");

    private FieldProvenance() {}

    static String path(String key) {
        return switch (key) {
            case "date" -> "/delivery_date";
            case "address" -> "/address/raw_text";
            case "locality","country_code","district","street","house_number","building","entrance","floor","apartment" -> "/address/"+key;
            case "window_start" -> "/window/start";
            case "window_end" -> "/window/end";
            case "contact_name" -> "/recipient/name";
            case "phone","instructions" -> "/recipient/"+key;
            case "recipient_company" -> "/recipient/company";
            case "recipient_role" -> "/recipient/role";
            case "cod_minor" -> "/cod/amount_minor";
            case "currency" -> "/cod/currency";
            case "length_mm","width_mm","height_mm" -> "/dimensions_mm/"+key.substring(0,key.length()-3);
            case "weight_kg" -> "/weight_grams";
            case "items_json" -> "/items";
            default -> "/"+key;
        };
    }

    static boolean present(JsonNode item,String path) {
        var value=item.at(path);
        if (value.isMissingNode() && path.startsWith("/recipient/")) {
            String key=path.substring("/recipient/".length());
            if (List.of("name","phone","instructions").contains(key)) value=item.path(key.equals("name")?"contact_name":key);
        }
        return !value.isMissingNode() && !value.isNull() && (!value.isTextual() || !value.asText().isBlank());
    }

    static void mark(ObjectNode output,String path,String origin,String reference,String unit,Long multiplier) {
        var item=output.putObject(path).put("origin",origin);
        if (!reference.isBlank()) item.put("reference",reference);
        if (!unit.isBlank()) item.put("unit",unit);
        if (multiplier!=null && multiplier!=1) item.put("multiplier",multiplier);
    }

    static void mark(ObjectNode output,String path,String origin,String reference) {
        mark(output,path,origin,reference,"",null);
    }

    static ObjectNode submitted(Db db,JsonNode item) {
        var output=db.json.createObjectNode();
        for (String name:FIELDS) payload(output,item,"/"+name,"/"+name);
        for (String name:ADDRESS) payload(output,item,"/address/"+name,"/address/"+name);
        for (String name:RECIPIENT) {
            String path="/recipient/"+name;
            if (item.at(path).isMissingNode() && List.of("name","phone","instructions").contains(name))
                payload(output,item,path,name.equals("name")?"/contact_name":"/"+name);
            else payload(output,item,path,path);
        }
        for (String path:List.of("/window/start","/window/end","/cod/amount_minor","/cod/currency",
            "/dimensions_mm/length","/dimensions_mm/width","/dimensions_mm/height")) payload(output,item,path,path);
        if (item.has("items")) {
            mark(output,"/items","CANONICAL","/items");
            for (String field:ITEM_FIELDS) {
                if (anyItemHas(item,field)) {
                    String path="/items/*/"+field;
                    mark(output,path,"CANONICAL",path);
                }
            }
        }
        defaults(output,item);
        return output;
    }

    private static void payload(ObjectNode output,JsonNode item,String target,String reference) {
        if (present(item,reference)) mark(output,target,"CANONICAL",reference);
    }

    static boolean anyItemHas(JsonNode item,String field) {
        String pointer=path(field);
        for (var line:item.path("items")) {
            var value=line.at(pointer);
            if (!value.isMissingNode() && !value.isNull()) return true;
        }
        return false;
    }

    static void defaults(ObjectNode output,JsonNode item) {
        for (String path:List.of("/window/start","/window/end","/window_rule","/service_seconds","/required","/activity_type")) {
            if (!present(item,path) && !output.has(path)) mark(output,path,"DEFAULT","");
        }
        if (item.has("cod") && !present(item,"/cod/currency") && !output.has("/cod/currency")) mark(output,"/cod/currency","DEFAULT","");
        if (item.path("items").isArray() && !item.path("items").isEmpty() && !output.has("/items/*/allocated_quantity"))
            mark(output,"/items/*/allocated_quantity","GENERATED","/items/*/quantity");
    }
}
