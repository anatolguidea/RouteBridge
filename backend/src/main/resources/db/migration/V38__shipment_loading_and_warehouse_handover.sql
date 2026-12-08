alter table proof_intents
    add column loading_stop_id uuid,
    add column handover_stop_id uuid,
    add column signer_role text,
    drop constraint proof_one_context,
    drop constraint proof_kind_matches_media,
    drop constraint proof_receipt_identity,
    add constraint proof_one_context check (num_nonnulls(attempt_id,reconciliation_event_id,loading_route_id,loading_stop_id,handover_stop_id)=1),
    add constraint proof_loading_stop_fk foreign key (tenant_id,loading_stop_id) references route_stops(tenant_id,id),
    add constraint proof_handover_stop_fk foreign key (tenant_id,handover_stop_id) references route_stops(tenant_id,id),
    add constraint proof_kind_matches_media check (
      kind in ('PHOTO','DOCUMENT') or (kind in ('SIGNATURE','RECEIPT','HANDOVER') and media_type='image/png')),
    add constraint proof_stop_kind check (
      (loading_stop_id is null or kind='DOCUMENT') and
      ((handover_stop_id is null and kind<>'HANDOVER') or (handover_stop_id is not null and kind='HANDOVER'))),
    add constraint proof_receipt_identity check (
      (signer_first_name is null and signer_last_name is null and signer_role is null
        and (kind not in ('RECEIPT','HANDOVER') or erase_requested_at is not null))
      or (kind in ('RECEIPT','HANDOVER') and signer_first_name is not null and signer_last_name is not null
        and char_length(signer_first_name) between 1 and 80 and char_length(signer_last_name) between 1 and 80
        and ((kind='RECEIPT' and signer_role is null) or (kind='HANDOVER' and signer_role is not null and signer_role='warehouse_receiver'))));

create index proof_loading_stop_lookup on proof_intents(tenant_id,loading_stop_id) where loading_stop_id is not null;
create index proof_handover_stop_lookup on proof_intents(tenant_id,handover_stop_id) where handover_stop_id is not null;
