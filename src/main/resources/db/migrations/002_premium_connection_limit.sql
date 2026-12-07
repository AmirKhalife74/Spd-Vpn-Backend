ALTER TABLE accounts ADD COLUMN max_concurrent_connections INTEGER
 CHECK (max_concurrent_connections IS NULL OR
        (typeof(max_concurrent_connections) = 'integer' AND max_concurrent_connections BETWEEN 1 AND 2147483647));
