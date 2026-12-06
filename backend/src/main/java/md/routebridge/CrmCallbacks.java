package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

@RestController
final class CrmCallbacks {
    record Signal(String account,String applicationToken,List<String> ids) {}
    private static final Set<String> BITRIX_DEALS=Set.of("ONCRMDEALADD","ONCRMDEALUPDATE","ONCRMDEALDELETE","ONCRMDEALMOVETOCATEGORY");
    private static final Set<String> AMO_ACTIONS=Set.of("add","update","status","delete","restore");
    private static final Pattern AMO_LEAD_ID=Pattern.compile("leads\\[(add|update|status|delete|restore)]\\[\\d+]\\[id]");
    private static final Pattern OBJECT_ID=Pattern.compile("[1-9][0-9]{0,17}");
    private final Db db;
    private final Crm crm;

    CrmCallbacks(Db db,Crm crm) { this.db=db;this.crm=crm; }

    @PostMapping("/callbacks/{provider}/{secret}") ResponseEntity<Void> event(HttpServletRequest req,
        @PathVariable String provider,@PathVariable String secret) throws IOException {
        if (!secret.matches("[A-Za-z0-9_-]{43}") || !Set.of("bitrix24","amocrm").contains(provider))
            throw Problem.missing("RESOURCE_NOT_FOUND");
        byte[] bytes=req.getInputStream().readNBytes(262_145);
        if (bytes.length>262_144) throw new Problem(413,"CALLBACK_TOO_LARGE",Map.of());
        boolean bitrix="bitrix24".equals(provider);
        var content=new String(bytes,StandardCharsets.UTF_8);
        var notice=content.stripLeading().startsWith("{")?jsonSignal(content,bitrix):formSignal(content,bitrix);
        crm.receiveCallback(provider.toUpperCase(Locale.ROOT),secret,bytes,notice);
        return ResponseEntity.accepted().build();
    }

    private Signal formSignal(String body,boolean bitrix) {
        String accountKey=bitrix?"auth[domain]":"account[id]";
        var controls=new HashMap<String,String>();
        var ids=new LinkedHashSet<String>();
        boolean fullScan=false;
        try {
            for (String pair:body.split("&",-1)) {
                var fields=pair.split("=",2);
                if (fields.length<2) continue;
                String key=URLDecoder.decode(fields[0],StandardCharsets.UTF_8);
                if (key.equals(accountKey) || bitrix && Set.of("event","auth[application_token]","data[FIELDS][ID]").contains(key)) {
                    if (controls.putIfAbsent(key,URLDecoder.decode(fields[1],StandardCharsets.UTF_8))!=null)
                        throw Problem.bad("INVALID_CALLBACK");
                } else if (!bitrix && AMO_LEAD_ID.matcher(key).matches()) {
                    ids.add(objectId(URLDecoder.decode(fields[1],StandardCharsets.UTF_8)));
                } else if (!bitrix && key.startsWith("contacts[")) {
                    fullScan=true;
                }
            }
        } catch (IllegalArgumentException malformed) {
            throw Problem.bad("INVALID_CALLBACK");
        }
        if (bitrix) return bitrixSignal(controls.get(accountKey),controls.get("auth[application_token]"),
            controls.get("event"),controls.get("data[FIELDS][ID]"));
        return new Signal(controls.get(accountKey),null,smallBatch(ids,fullScan));
    }

    private Signal jsonSignal(String body,boolean bitrix) {
        JsonNode root;
        try { root=db.json.readTree(body); }
        catch (IOException malformed) { throw Problem.bad("INVALID_CALLBACK"); }
        if (bitrix) return bitrixSignal(root.path("auth").path("domain").asText(null),
            root.path("auth").path("application_token").asText(null),root.path("event").asText(null),
            root.path("data").path("FIELDS").path("ID").asText(null));
        var ids=new LinkedHashSet<String>();
        for (String action:AMO_ACTIONS) {
            for (var item:root.path("leads").path(action)) ids.add(objectId(item.path("id").asText(null)));
        }
        return new Signal(root.path("account").path("id").asText(null),null,smallBatch(ids,root.has("contacts")));
    }

    private Signal bitrixSignal(String account,String token,String event,String id) {
        return new Signal(account,token,event!=null && BITRIX_DEALS.contains(event)?List.of(objectId(id)):List.of());
    }

    private List<String> smallBatch(Set<String> ids,boolean fullScan) {
        return fullScan || ids.size()>50?List.of():List.copyOf(ids);
    }

    private String objectId(String value) {
        if (value==null || !OBJECT_ID.matcher(value).matches()) throw Problem.bad("INVALID_CALLBACK_OBJECT_ID");
        return value;
    }
}
