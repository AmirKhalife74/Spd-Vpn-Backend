ALTER TABLE sources ADD COLUMN collection_enabled INTEGER NOT NULL DEFAULT 1 CHECK(collection_enabled IN (0,1));
ALTER TABLE sources ADD COLUMN probing_enabled INTEGER NOT NULL DEFAULT 1 CHECK(probing_enabled IN (0,1));
