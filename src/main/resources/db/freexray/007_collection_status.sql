ALTER TABLE sources ADD COLUMN accepted_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sources ADD COLUMN fetch_status TEXT NOT NULL DEFAULT 'NEVER';
ALTER TABLE sources ADD COLUMN fetch_error_code TEXT;
UPDATE sources SET accepted_count=(SELECT count(*) FROM source_profiles p WHERE p.source_id=sources.id AND p.present=1),
 fetch_status=CASE WHEN last_fetch_at IS NULL THEN 'NEVER' WHEN last_fetch_at=last_success_at THEN 'SUCCESS' ELSE 'FAILED' END;
