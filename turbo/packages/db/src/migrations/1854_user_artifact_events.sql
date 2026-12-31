CREATE TABLE "user_artifact_event_sequences" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"last_seq_id" bigint NOT NULL,
	CONSTRAINT "user_artifact_event_sequences_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE TABLE "user_artifact_events" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"seq_id" bigint NOT NULL,
	"artifact_id" uuid NOT NULL,
	"favorited_at" timestamp,
	"created_at" timestamp NOT NULL,
	CONSTRAINT "user_artifact_events_user_id_org_id_seq_id_pk" PRIMARY KEY("user_id","org_id","seq_id")
);
--> statement-breakpoint
CREATE TABLE "user_artifact_snapshots" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"through_seq" bigint NOT NULL,
	"rows" jsonb NOT NULL,
	CONSTRAINT "user_artifact_snapshots_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE INDEX "user_artifact_events_expiry" ON "user_artifact_events" USING btree ("created_at");