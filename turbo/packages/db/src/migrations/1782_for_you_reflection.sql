CREATE TABLE "member_reflections" (
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"content" text NOT NULL,
	"last_updated_at" timestamp NOT NULL,
	CONSTRAINT "member_reflections_org_id_user_id_pk" PRIMARY KEY("org_id","user_id")
);
--> statement-breakpoint
ALTER TABLE "proactive_occurrences" DROP CONSTRAINT "chk_proactive_occurrence_task";--> statement-breakpoint
ALTER TABLE "proactive_schedules" DROP CONSTRAINT "chk_proactive_schedule_task";--> statement-breakpoint
ALTER TABLE "proactive_occurrences" ADD CONSTRAINT "chk_proactive_occurrence_task" CHECK ("proactive_occurrences"."task" IN ('morning-brief','suggestions','learning', 'reflection')) NOT VALID;--> statement-breakpoint
ALTER TABLE "proactive_schedules" ADD CONSTRAINT "chk_proactive_schedule_task" CHECK ("proactive_schedules"."task" IN ('morning-brief', 'suggestions', 'learning', 'reflection')) NOT VALID;