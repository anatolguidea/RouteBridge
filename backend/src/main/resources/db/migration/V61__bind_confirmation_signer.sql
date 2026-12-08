alter table confirmation_files add column signer_commitment text
    check (signer_commitment is null or (kind='RECEIPT' and signer_commitment ~ '^[0-9a-f]{64}$'));
