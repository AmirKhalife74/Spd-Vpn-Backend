ALTER TABLE sources ADD COLUMN publication_enabled INTEGER NOT NULL DEFAULT 1 CHECK(publication_enabled IN (0,1));
