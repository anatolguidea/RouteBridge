package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;

record BitrixSource(String adapter,int entityTypeId) {
    static final String CLASSIC="bitrix-deal-classic";
    static final String DEAL="bitrix-deal-rest-v3";
    static final String LEAD="bitrix-lead-rest-v3";
    static final String SPA="bitrix-spa-rest-v3";
    static final String SALE="bitrix-sale-orders";

    static BitrixSource requested(String adapter,JsonNode request) {
        if (request.has("entity_type_id") && !SPA.equals(adapter)) throw Problem.bad("INVALID_BITRIX_ENTITY_TYPE");
        return switch (adapter) {
            case CLASSIC,DEAL -> new BitrixSource(adapter,2);
            case LEAD -> new BitrixSource(adapter,1);
            case SALE -> new BitrixSource(adapter,0);
            case SPA -> {
                var id=request.path("entity_type_id");
                if (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue()<128)
                    throw Problem.bad("INVALID_BITRIX_ENTITY_TYPE");
                yield new BitrixSource(adapter,id.intValue());
            }
            default -> throw Problem.bad("INVALID_SOURCE_PROFILE");
        };
    }

    boolean v3() { return DEAL.equals(adapter) || LEAD.equals(adapter) || SPA.equals(adapter); }
    boolean lead() { return entityTypeId==1; }
    boolean spa() { return SPA.equals(adapter); }
    boolean sale() { return SALE.equals(adapter); }
    Integer storedEntityTypeId() { return v3()||sale()?entityTypeId:null; }
    String entity() { return sale()?"sale-order":spa()?"smart-process":lead()?"lead":"deal"; }
    String method(String action) {
        return "crm."+(spa()?"smartprocess"+entityTypeId:lead()?"lead":"deal")+"."+action;
    }

    String cardPath(String id) {
        if (spa()) return "/crm/type/"+entityTypeId+"/details/"+id+"/";
        return "/crm/"+(lead()?"lead":"deal")+"/details/"+id+"/";
    }
}
