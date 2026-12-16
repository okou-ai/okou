-- Clear dead index entries sooner for retention scans that restart at the oldest event.
ALTER TABLE "public"."chat_events" SET (autovacuum_vacuum_scale_factor = 0.005);
