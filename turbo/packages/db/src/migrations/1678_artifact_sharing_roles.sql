CREATE TABLE "artifact_content_edits" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"artifact_id" uuid NOT NULL,
	"editor_user_id" text,
	"base_revision" uuid NOT NULL,
	"target_id" uuid NOT NULL,
	"size_bytes" bigint NOT NULL,
	"checksum" text,
	"committed_at" timestamp,
	"created_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
CREATE TABLE "artifact_editor_visits" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"artifact_id" uuid NOT NULL,
	CONSTRAINT "artifact_editor_visits_user_id_org_id_artifact_id_pk" PRIMARY KEY("user_id","org_id","artifact_id")
);
--> statement-breakpoint
ALTER TABLE "artifact_shares" ADD COLUMN "role" varchar(8) DEFAULT 'viewer' NOT NULL;--> statement-breakpoint
ALTER TABLE "artifacts" ADD COLUMN "organization_role" varchar(8) DEFAULT 'viewer' NOT NULL;--> statement-breakpoint
ALTER TABLE "artifacts" ADD COLUMN "public_role" varchar(8) DEFAULT 'viewer' NOT NULL;--> statement-breakpoint
ALTER TABLE "artifacts" ADD COLUMN "current_file_id" uuid;--> statement-breakpoint
ALTER TABLE "artifact_content_edits" ADD CONSTRAINT "artifact_content_edits_artifact_id_artifacts_id_fk" FOREIGN KEY ("artifact_id") REFERENCES "public"."artifacts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "artifact_editor_visits" ADD CONSTRAINT "artifact_editor_visits_artifact_id_artifacts_id_fk" FOREIGN KEY ("artifact_id") REFERENCES "public"."artifacts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "artifact_content_edits_artifact_idx" ON "artifact_content_edits" USING btree ("artifact_id");--> statement-breakpoint
ALTER TABLE "artifacts" ADD CONSTRAINT "artifacts_current_file_id_files_id_fk" FOREIGN KEY ("current_file_id") REFERENCES "public"."files"("id") ON DELETE no action ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "artifacts_workspace_editors_idx" ON "artifacts" USING btree ("org_id","created_at" DESC NULLS LAST,"id" DESC NULLS LAST) WHERE "artifacts"."deleted_at" IS NULL AND "artifacts"."visibility" = 'organization' AND "artifacts"."organization_role" = 'editor';--> statement-breakpoint
ALTER TABLE "artifact_shares" ADD CONSTRAINT "artifact_shares_role_check" CHECK ("artifact_shares"."role" IN ('viewer', 'editor'));--> statement-breakpoint
ALTER TABLE "artifacts" ADD CONSTRAINT "artifacts_organization_role_check" CHECK ("artifacts"."organization_role" IN ('viewer', 'editor'));--> statement-breakpoint
ALTER TABLE "artifacts" ADD CONSTRAINT "artifacts_public_role_check" CHECK ("artifacts"."public_role" IN ('viewer', 'editor'));