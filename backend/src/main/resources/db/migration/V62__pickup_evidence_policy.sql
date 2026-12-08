alter table tenants add column pickup_evidence_policy text
    check (pickup_evidence_policy in ('optional', 'signed_receipt', 'receipt_and_document'));
