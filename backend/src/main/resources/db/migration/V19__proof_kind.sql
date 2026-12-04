ALTER TABLE proof_intents ADD COLUMN kind text NOT NULL DEFAULT 'PHOTO',
  ADD CONSTRAINT proof_kind_matches_media CHECK (
    kind = 'PHOTO' OR (kind = 'SIGNATURE' AND media_type = 'image/png')
  );
