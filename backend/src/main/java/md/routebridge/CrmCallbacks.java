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
    record Signal(String account,String applicationToken,List<String> ids,String subdomain,Integer bitrixEntityType) {
        Signal(String account,String applicationToken,List<String> ids) { this(account,applicationToken,ids,null,null); }
    }
    private static final Set<String> BITRIX_DEALS=Set.of("ONCRMDEALADD","ONCRMDEALUPDATE","ONCRMDEALDELETE","ONCRMDEALMOVETOCATEGORY");
    private static final Set<String> BITRIX_LEADS=Set.of("ONCRMLEADADD","ONCRMLEADUPDATE","ONCRMLEADDELETE");
    private static final Pattern BITRIX_DYNAMIC=Pattern.compile("ONCRMDYNAMICITEM(?:ADD|UPDATE|DELETE)(?:_([1-9][0-9]{0,9}))?");
    private static final Set<String> BITRIX_CONTROLS=Set.of("event","auth[application_token]","data[FIELDS][ID]","data[FIELDS][ENTITY_TYPE_ID]");
    private static final Set<String> AMO_ACTIONS=Set.of("add","update","status","delete","restore");
    private static final Pattern AMO_LEAD_ID=Pattern.compile("leads\\[(add|update|status|delete|restore)]\\[\\d+]\\[id]");
    private static final Pattern KOMMO_EVENT_ACCOUNT=Pattern.compile("(?:leads|contacts|companies|catalogs)\\[[a-z_]+]\\[\\d+]\\[account_id]");
    private static final Pattern OBJECT_ID=Pattern.compile("[1-9][0-9]{0,17}");
    private final Db db;
    private final Crm crm;

    CrmCallbacks(Db db,Crm crm) { this.db=db;this.crm=crm; }

    @PostMapping("/callbacks/{provider}/{secret}") ResponseEntity<Void> event(HttpServletRequest req,
        @PathVariable String provider,@PathVariable String secret) throws IOException {
        if (!secret.matches("[A-Za-z0-9_-]{43}") || !Set.of("bitrix24","amocrm","kommo").contains(provider))
            throw Problem.missing("RESOURCE_NOT_FOUND");
        byte[] bytes=req.getInputStream().readNBytes(262_145);
        if (bytes.length>262_144) throw new Problem(413,"CALLBACK_TOO_LARGE",Map.of());
        boolean bitrix="bitrix24".equals(provider);
        boolean kommo="kommo".equals(provider);
        var content=new String(bytes,StandardCharsets.UTF_8);
        var notice=content.stripLeading().startsWith("{")?jsonSignal(content,bitrix,kommo):formSignal(content,bitrix,kommo);
        crm.receiveCallback(provider.toUpperCase(Locale.ROOT),secret,bytes,notice);
        return ResponseEntity.accepted().build();
    }

    private Signal formSignal(String body,boolean bitrix,boolean kommo) {
        String accountKey=bitrix?"auth[domain]":"account[id]";
        var controls=new HashMap<String,String>();
        var ids=new LinkedHashSet<String>();
        var accounts=new HashSet<String>();
        boolean fullScan=false;
        try {
            for (String pair:body.split("&",-1)) {
                var fields=pair.split("=",2);
                if (fields.length<2) continue;
                String key=URLDecoder.decode(fields[0],StandardCharsets.UTF_8);
                if (key.equals(accountKey) || kommo && key.equals("account[subdomain]")
                    || bitrix && BITRIX_CONTROLS.contains(key)) {
                    if (controls.putIfAbsent(key,URLDecoder.decode(fields[1],StandardCharsets.UTF_8))!=null)
                        throw Problem.bad("INVALID_CALLBACK");
                } else if (!bitrix && AMO_LEAD_ID.matcher(key).matches()) {
                    ids.add(objectId(URLDecoder.decode(fields[1],StandardCharsets.UTF_8)));
                }
                if (kommo && KOMMO_EVENT_ACCOUNT.matcher(key).matches())
                    accounts.add(objectId(URLDecoder.decode(fields[1],StandardCharsets.UTF_8)));
                if (!bitrix && (key.startsWith("contacts[") || kommo && (key.startsWith("companies[") || key.startsWith("catalogs[")))) {
                    fullScan=true;
                }
            }
        } catch (IllegalArgumentException malformed) {
            throw Problem.bad("INVALID_CALLBACK");
        }
        if (bitrix) return bitrixSignal(controls.get(accountKey),controls.get("auth[application_token]"),
            controls.get("event"),controls.get("data[FIELDS][ID]"),controls.get("data[FIELDS][ENTITY_TYPE_ID]"));
        if (kommo) return kommoSignal(controls.get(accountKey),controls.get("account[subdomain]"),accounts,ids,fullScan);
        return new Signal(controls.get(accountKey),null,smallBatch(ids,fullScan));
    }

    private Signal jsonSignal(String body,boolean bitrix,boolean kommo) {
        JsonNode root;
        try { root=db.json.readTree(body); }
        catch (IOException malformed) { throw Problem.bad("INVALID_CALLBACK"); }
        if (bitrix) return bitrixSignal(root.path("auth").path("domain").asText(null),
            root.path("auth").path("application_token").asText(null),root.path("event").asText(null),
            root.at("/data/FIELDS/ID").asText(null),root.at("/data/FIELDS/ENTITY_TYPE_ID").asText(null));
        var ids=new LinkedHashSet<String>();
        for (String action:AMO_ACTIONS) {
            for (var item:root.path("leads").path(action)) ids.add(objectId(item.path("id").asText(null)));
        }
        if (kommo) {
            var accounts=new HashSet<String>();
            for (String entity:List.of("leads","contacts","companies","catalogs")) {
                for (var action:root.path(entity)) {
                    for (var item:action) if (item.has("account_id")) accounts.add(objectId(item.path("account_id").asText(null)));
                }
            }
            return kommoSignal(root.path("account").path("id").asText(null),root.path("account").path("subdomain").asText(null),
                accounts,ids,root.has("contacts")||root.has("companies")||root.has("catalogs"));
        }
        return new Signal(root.path("account").path("id").asText(null),null,smallBatch(ids,root.has("contacts")));
    }

    private Signal kommoSignal(String account,String subdomain,Set<String> accounts,Set<String> ids,boolean fullScan) {
        if (account!=null) accounts.add(objectId(account));
        if (accounts.size()>1 || subdomain!=null && !subdomain.matches("(?i)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
            throw Problem.bad("INVALID_CALLBACK");
        if (ids.isEmpty() && !fullScan) throw Problem.bad("UNSUPPORTED_CRM_CALLBACK_EVENT");
        return new Signal(accounts.stream().findFirst().orElse(null),null,smallBatch(ids,fullScan),subdomain,null);
    }

    private Signal bitrixSignal(String account,String token,String event,String id,String type) {
        if (event==null) return new Signal(account,token,List.of());
        if (BITRIX_DEALS.contains(event)) return new Signal(account,token,List.of(objectId(id)),null,2);
        if (BITRIX_LEADS.contains(event)) return new Signal(account,token,List.of(objectId(id)),null,1);
        if ("ONSALEORDERSAVED".equals(event)) return new Signal(account,token,List.of(objectId(id)),null,0);
        var dynamic=BITRIX_DYNAMIC.matcher(event);
        if (!dynamic.matches()) return new Signal(account,token,List.of());
        if (type==null || !type.matches("[1-9][0-9]{0,9}")) throw Problem.bad("INVALID_CALLBACK");
        long entity=Long.parseLong(type);
        if (entity<128 || entity>Integer.MAX_VALUE || dynamic.group(1)!=null && !type.equals(dynamic.group(1)))
            throw Problem.bad("INVALID_CALLBACK");
        return new Signal(account,token,List.of(objectId(id)),null,(int)entity);
    }

    private List<String> smallBatch(Set<String> ids,boolean fullScan) {
        return fullScan || ids.size()>50?List.of():List.copyOf(ids);
    }

    private String objectId(String value) {
        if (value==null || !OBJECT_ID.matcher(value).matches()) throw Problem.bad("INVALID_CALLBACK_OBJECT_ID");
        return value;
    }
}
