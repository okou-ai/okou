-- Drop active_agent_runs.debug_run, framework and framework_session_id.
-- #55742 removed every reader and writer: the Thread binding owns native
-- session identity, framework duplicated launch_snapshot.framework, and
-- debug_run was never read. The active-run-session-columns-independent-api
-- rollback floor (the commit adding that marker) excludes every API that still
-- names them on launch, event capture or completion. No constraint, index,
-- trigger, view or function references these columns. Each DROP COLUMN is
-- catalog-only and holds ACCESS EXCLUSIVE briefly under the default
-- lock_timeout.
ALTER TABLE "active_agent_runs" DROP COLUMN "debug_run";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "framework";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "framework_session_id";