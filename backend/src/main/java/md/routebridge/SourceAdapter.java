package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

interface SourceAdapter<C,P> {
    enum Operation {
        PROBE, DISCOVER_SCHEMA, READ_SNAPSHOT, READ_CHANGES, FETCH_BY_IDS, READ_RELATIONS, PARSE_VERIFIED_CALLBACK,
        APPLY_PROJECTION, HEALTH
    }

    enum Support { AVAILABLE, CONFIGURATION_REQUIRED, UNAVAILABLE }

    String probe(C source);
    JsonNode discoverSchema(C source);
    P readSnapshot(C source,int cursor);
    P readChanges(C source,Instant since,Instant through,int cursor);
    JsonNode fetchByIds(C source,String id);
    JsonNode readRelations(C source,JsonNode row);
    CrmCallbacks.Signal parseVerifiedCallback(CrmCallbacks.Signal verified);
    boolean applyProjection(C source,String field,String id,String value,BooleanSupplier pending);
    Map<String,?> health(C source);

    record Profile(String entity,String api,Set<Operation> available,Set<Operation> configurable) {
        Map<String,String> capabilities() {
            var result=new TreeMap<String,String>();
            for (var operation:Operation.values()) result.put(operation.name().toLowerCase(Locale.ROOT),
                (available.contains(operation)?Support.AVAILABLE:configurable.contains(operation)?
                    Support.CONFIGURATION_REQUIRED:Support.UNAVAILABLE).name().toLowerCase(Locale.ROOT));
            return result;
        }
    }

    static Profile describe(String profile) {
        var crm=EnumSet.of(Operation.PROBE,Operation.DISCOVER_SCHEMA,Operation.READ_SNAPSHOT,Operation.FETCH_BY_IDS,
            Operation.PARSE_VERIFIED_CALLBACK,Operation.HEALTH);
        return switch (profile) {
            case "amocrm-lead-v4", "kommo-lead-v4" -> new Profile("lead","v4",crm,
                EnumSet.of(Operation.READ_CHANGES,Operation.READ_RELATIONS,Operation.APPLY_PROJECTION));
            case BitrixSource.CLASSIC -> new Profile("deal","classic",crm,
                EnumSet.of(Operation.READ_CHANGES,Operation.READ_RELATIONS,Operation.APPLY_PROJECTION));
            case BitrixSource.DEAL,BitrixSource.LEAD,BitrixSource.SPA -> new Profile(
                switch (profile) {case BitrixSource.DEAL -> "deal";case BitrixSource.LEAD -> "lead";default -> "smart-process";},"rest-3.0",crm,
                EnumSet.of(Operation.READ_CHANGES,Operation.READ_RELATIONS,Operation.APPLY_PROJECTION));
            case BitrixSource.SALE -> new Profile("sale-order","classic",crm,
                EnumSet.of(Operation.READ_CHANGES,Operation.READ_RELATIONS));
            case JsonSources.PROFILE -> new Profile("configured-record","mapped-1",
                EnumSet.of(Operation.HEALTH,Operation.APPLY_PROJECTION),EnumSet.of(Operation.READ_SNAPSHOT,Operation.READ_CHANGES));
            case "canonical-api" -> new Profile("record","1.1",
                EnumSet.of(Operation.READ_SNAPSHOT,Operation.READ_CHANGES,Operation.HEALTH),Set.of());
            case "assisted-file","onec-assisted-file" -> new Profile("record","1.1",
                EnumSet.of(Operation.READ_SNAPSHOT,Operation.HEALTH),Set.of());
            case "onec-odata3-agent" -> new Profile("configured-document","odata-3",
                EnumSet.of(Operation.READ_SNAPSHOT,Operation.READ_CHANGES,Operation.HEALTH),
                EnumSet.of(Operation.PROBE,Operation.DISCOVER_SCHEMA,Operation.READ_RELATIONS,Operation.APPLY_PROJECTION));
            case "onec-http-exchange" -> new Profile("configured-document","exchange-1",
                EnumSet.of(Operation.READ_SNAPSHOT,Operation.READ_CHANGES,Operation.HEALTH),EnumSet.of(Operation.APPLY_PROJECTION));
            default -> throw Problem.bad("INVALID_SOURCE_PROFILE");
        };
    }
}
