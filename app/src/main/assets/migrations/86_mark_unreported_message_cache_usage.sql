-- Only rows created before migration 47 reported cache accounting are known to be unreported.
-- Without the migration timestamp, preserve zero because it may be a real reported cache miss.
UPDATE agent_messages
SET cachedInputTokens = -1
WHERE inputTokens > 0
  AND cachedInputTokens = 0
  AND timestamp < (
      SELECT executed_at FROM migration_history WHERE version = 47
  );
