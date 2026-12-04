ALTER TABLE knowledge_space ADD COLUMN routing_hints jsonb NOT NULL DEFAULT '{}'::jsonb;
