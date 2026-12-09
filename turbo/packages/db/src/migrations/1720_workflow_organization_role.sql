ALTER TABLE "archived_proactive_workflows" ADD COLUMN "organization_role" varchar(8) DEFAULT 'viewer' NOT NULL;--> statement-breakpoint
ALTER TABLE "workflows" ADD COLUMN "organization_role" varchar(8) DEFAULT 'viewer' NOT NULL;--> statement-breakpoint
ALTER TABLE "workflows" ADD CONSTRAINT "workflows_organization_role_check" CHECK ("workflows"."organization_role" IN ('viewer', 'editor'));