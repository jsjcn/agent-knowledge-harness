ALTER TABLE regression_case ADD COLUMN required_claims jsonb NOT NULL DEFAULT '[]'
    CHECK (jsonb_typeof(required_claims)='array' AND jsonb_array_length(required_claims)<=5);
