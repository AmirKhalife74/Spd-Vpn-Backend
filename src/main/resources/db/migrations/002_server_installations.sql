-- Dedicated operations DB only; never apply to accounts.sqlite.
CREATE TABLE installation_credentials(installation_hash TEXT PRIMARY KEY, credential_hash TEXT NOT NULL, updated INTEGER NOT NULL, activated INTEGER NOT NULL DEFAULT 0, previous_hash TEXT, rotation_request_hash TEXT, rotation_cipher TEXT, rotation_until INTEGER);
ALTER TABLE registrations ADD COLUMN subject_cipher TEXT;
ALTER TABLE targets ADD COLUMN subject_hash TEXT;
-- Phase 2 client-issued credentials are not silently trusted by the new contract.
UPDATE registrations SET enabled=0,marketing=0,token_cipher=NULL,token_hash=NULL,subject_hash=NULL,tier='FREE';
