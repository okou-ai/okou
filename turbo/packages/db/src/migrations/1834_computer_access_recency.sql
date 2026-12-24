-- okou:non-transactional
CREATE INDEX CONCURRENTLY IF NOT EXISTS "idx_audit_events_computer_access" ON "audit_events" USING btree ("org_id","user_id","device_id","occurred_at" DESC NULLS LAST) WHERE "audit_events"."type" = 'remote_device' AND "audit_events"."action" = 'connection.accessed'
    AND "audit_events"."outcome" = 'success' AND "audit_events"."actor_type" = 'user' AND "audit_events"."run_id" IS NULL
    AND "audit_events"."details"->>'operation' IN ('terminal', 'remote_desktop');