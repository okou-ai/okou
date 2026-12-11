-- Drop the retired legacy Desktop command queue. Release 2 (#55677) removed
-- every producer, and Release 3a (#55698, f444ea40d1) removed the last API
-- readers and writers: the device-deletion CTE branches and the retention
-- cron. The remote-shell-command-tables-independent-api rollback floor pins
-- f444ea40d1, so no supported rollback target names either table. Audit
-- events reference commands, so they drop first. RESTRICT fails instead of
-- silently dropping an unexpected dependent object.
DROP TABLE "computer_use_command_audit_events" RESTRICT;--> statement-breakpoint
DROP TABLE "computer_use_commands" RESTRICT;
