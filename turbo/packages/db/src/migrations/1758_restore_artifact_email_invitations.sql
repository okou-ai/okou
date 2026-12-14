CREATE TABLE "artifact_email_invitations" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"org_id" text NOT NULL,
	"artifact_id" uuid NOT NULL,
	"email" text NOT NULL,
	"role" varchar(8) DEFAULT 'viewer' NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "artifact_email_invitations_role_check" CHECK ("artifact_email_invitations"."role" IN ('viewer', 'editor')),
	CONSTRAINT "artifact_email_invitations_email_check" CHECK ("artifact_email_invitations"."email" = lower(btrim("artifact_email_invitations"."email")) AND length("artifact_email_invitations"."email") > 0)
);
--> statement-breakpoint
ALTER TABLE "artifact_email_invitations" ADD CONSTRAINT "artifact_email_invitations_artifact_id_artifacts_id_fk" FOREIGN KEY ("artifact_id") REFERENCES "public"."artifacts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE UNIQUE INDEX "artifact_email_invitations_artifact_email_idx" ON "artifact_email_invitations" USING btree ("artifact_id","email");