CREATE TABLE "run_estimate_outcomes" (
	"run_id" uuid PRIMARY KEY NOT NULL,
	"completed_at" timestamp NOT NULL,
	"settled_at" timestamp NOT NULL,
	"actual_seconds" integer NOT NULL,
	"actual_credits" bigint NOT NULL,
	"image_credits" bigint NOT NULL,
	"steered" boolean NOT NULL,
	CONSTRAINT "run_estimate_outcomes_totals_check" CHECK ("run_estimate_outcomes"."actual_seconds" >= 0 AND "run_estimate_outcomes"."image_credits" BETWEEN 0 AND "run_estimate_outcomes"."actual_credits")
);
--> statement-breakpoint
CREATE TABLE "run_estimate_parameters" (
	"kind" text NOT NULL,
	"baseline" text NOT NULL,
	"as_of" date NOT NULL,
	"seconds_per_unit" integer NOT NULL,
	"credits_per_unit" integer NOT NULL,
	"training_runs" integer NOT NULL,
	"validation_runs" integer NOT NULL,
	CONSTRAINT "run_estimate_parameters_baseline_kind_as_of_pk" PRIMARY KEY("baseline","kind","as_of"),
	CONSTRAINT "run_estimate_parameters_kind_check" CHECK ("run_estimate_parameters"."kind" IN ('presentation', 'document', 'report', 'website', 'image')),
	CONSTRAINT "run_estimate_parameters_values_check" CHECK ("run_estimate_parameters"."seconds_per_unit" > 0 AND "run_estimate_parameters"."credits_per_unit" >= 0 AND "run_estimate_parameters"."training_runs" > 0 AND "run_estimate_parameters"."validation_runs" > 0)
);
--> statement-breakpoint
ALTER TABLE "run_estimate_outcomes" ADD CONSTRAINT "run_estimate_outcomes_run_id_run_estimates_run_id_fk" FOREIGN KEY ("run_id") REFERENCES "public"."run_estimates"("run_id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "idx_run_estimate_outcomes_completed_at" ON "run_estimate_outcomes" USING btree ("completed_at");--> statement-breakpoint
CREATE INDEX "idx_run_estimates_created_at" ON "run_estimates" USING btree ("created_at");