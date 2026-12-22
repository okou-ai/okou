CREATE TABLE "api_tasks" (
	"kind" text NOT NULL,
	"task_key" text NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"available_at" timestamp DEFAULT now() NOT NULL,
	"attempt" integer DEFAULT 0 NOT NULL,
	"completed_at" timestamp,
	"failed_at" timestamp,
	CONSTRAINT "api_tasks_kind_task_key_pk" PRIMARY KEY("kind","task_key"),
	CONSTRAINT "api_tasks_attempt_check" CHECK ("api_tasks"."attempt" >= 0),
	CONSTRAINT "api_tasks_outcome_check" CHECK (("api_tasks"."completed_at" IS NULL AND "api_tasks"."failed_at" IS NULL)
          OR ("api_tasks"."attempt" > 0 AND num_nonnulls("api_tasks"."completed_at", "api_tasks"."failed_at") = 1))
);
--> statement-breakpoint
CREATE INDEX "idx_api_tasks_due" ON "api_tasks" USING btree ("kind","available_at","task_key") WHERE "api_tasks"."completed_at" IS NULL AND "api_tasks"."failed_at" IS NULL;