package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

final class DeliveryConfirmation {
    private DeliveryConfirmation() {}

    static final Set<String> POLICIES=Set.of("optional","signed_receipt","receipt_and_document");
    private static final Set<String> EXCEPTIONS=Set.of("signer_unavailable","signature_refused","document_unavailable");

    record File(UUID id,String kind,String sha256,String signerCommitment) {}
    record Declaration(String exception,List<File> files) {
        void save(Db db,UUID tenant,UUID event) {
            if (exception==null && files.isEmpty()) return;
            db.run("insert into delivery_confirmation(tenant_id,event_id,exception) values(?,?,?)",tenant,event,exception);
            for (File file:files) db.run("""
                insert into confirmation_files(tenant_id,event_id,proof_id,kind,sha256,signer_commitment) values(?,?,?,?,?,?)
                """,tenant,event,file.id(),file.kind(),file.sha256(),file.signerCommitment());
        }
    }

    static void verifyQuantities(Db db,JsonNode event,Map<String,Object> snapshot) {
        var items=db.read(snapshot.get("commercial_snapshot")).path("items");
        if (items.isEmpty()) return;
        JsonNode quantities=event.path("confirmed_items");
        if (!quantities.isArray() || quantities.size()!=items.size()) throw Problem.conflict("QUANTITIES_REQUIRED");
        var expected=new HashMap<String,java.math.BigDecimal>();
        for (var item:items) expected.put(item.path("line_id").asText(),ShipmentDetails.decimal(item,"allocated_quantity"));
        for (var item:quantities) {
            var amount=expected.remove(Problem.text(item,"line_id",150));
            if (amount==null || amount.compareTo(ShipmentDetails.decimal(item,"quantity"))!=0)
                throw Problem.bad("QUANTITIES_MISMATCH");
        }
    }

    static Declaration declare(Db db,UUID tenant,JsonNode event,String kind,String policy) {
        JsonNode data=event.path("confirmation");
        boolean supported=Set.of("DELIVERED","PICKED_UP").contains(kind);
        boolean required=supported && !"optional".equals(policy);
        if (data.isMissingNode()) {
            if (required) throw Problem.conflict("CONFIRMATION_REQUIRED");
            return new Declaration(null,List.of());
        }
        if (!supported || !data.isObject()) throw Problem.bad("INVALID_CONFIRMATION");
        String exception=Problem.nullable(data,"exception",40);
        if (exception!=null && !EXCEPTIONS.contains(exception)) throw Problem.bad("INVALID_CONFIRMATION_EXCEPTION");
        JsonNode files=data.path("files");
        if (!files.isArray() || files.size()>4) throw Problem.bad("INVALID_CONFIRMATION");
        var declared=new ArrayList<File>();
        var ids=new HashSet<UUID>();
        for (JsonNode file:files) {
            UUID id=Problem.id(file,"proof_id");
            String role=Problem.text(file,"kind",16),hash=Problem.text(file,"sha256",64);
            if (!ids.add(id) || !Set.of("RECEIPT","DOCUMENT").contains(role) || !hash.matches("[0-9a-f]{64}"))
                throw Problem.bad("INVALID_CONFIRMATION");
            String signerCommitment=file.has("signer_commitment")?Problem.text(file,"signer_commitment",64):null;
            if (signerCommitment!=null && (!role.equals("RECEIPT") || !signerCommitment.matches("[0-9a-f]{64}")))
                throw Problem.bad("INVALID_CONFIRMATION");
            if (db.optional("""
                select id from proof_intents where tenant_id=? and id=?
                union all select proof_id from confirmation_files where tenant_id=? and proof_id=?
                """,tenant,id,tenant,id).isPresent()) throw Problem.conflict("PROOF_ID_REUSED");
            declared.add(new File(id,role,hash,signerCommitment));
        }
        long receipts=declared.stream().filter(file->file.kind().equals("RECEIPT")).count();
        boolean receiptRequired=required && !Set.of("signer_unavailable","signature_refused").contains(Objects.toString(exception,""));
        if (receipts>1 || receiptRequired && receipts!=1 ||
            required && "receipt_and_document".equals(policy) && !"document_unavailable".equals(exception)
                && declared.size()==receipts)
            throw Problem.conflict("CONFIRMATION_REQUIRED");
        if ("document_unavailable".equals(exception) && !"receipt_and_document".equals(policy))
            throw Problem.bad("INVALID_CONFIRMATION_EXCEPTION");
        return new Declaration(exception,List.copyOf(declared));
    }
}
