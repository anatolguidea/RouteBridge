alter table proof_intents
    drop constraint proof_stop_kind,
    drop constraint proof_loading_document,
    drop constraint proof_receipt_identity,
    add constraint proof_stop_kind check (
      (loading_stop_id is null or kind='DOCUMENT') and
      (loading_route_id is null or kind in ('DOCUMENT','HANDOVER')) and
      (handover_stop_id is null or kind='HANDOVER') and
      (kind<>'HANDOVER' or handover_stop_id is not null or loading_route_id is not null)),
    add constraint proof_receipt_identity check (
      (signer_first_name is null and signer_last_name is null and signer_role is null
        and (kind not in ('RECEIPT','HANDOVER') or erase_requested_at is not null))
      or (kind in ('RECEIPT','HANDOVER') and signer_first_name is not null and signer_last_name is not null
        and char_length(signer_first_name) between 1 and 80 and char_length(signer_last_name) between 1 and 80
        and ((kind='RECEIPT' and (signer_role is null or signer_role='pickup_sender'))
          or (kind='HANDOVER' and signer_role is not null and signer_role=
            case when loading_route_id is not null then 'warehouse_sender' else 'warehouse_receiver' end))));
