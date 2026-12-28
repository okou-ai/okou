CREATE TABLE "presentation_timings" (
	"as_of" date PRIMARY KEY NOT NULL,
	"samples" integer NOT NULL,
	"p20" integer NOT NULL,
	"p50" integer NOT NULL,
	"p90" integer NOT NULL,
	CONSTRAINT "presentation_timings_order" CHECK ("presentation_timings"."samples" >= 0 AND "presentation_timings"."p20" > 0 AND "presentation_timings"."p20" <= "presentation_timings"."p50" AND "presentation_timings"."p50" <= "presentation_timings"."p90")
);
--> statement-breakpoint
ALTER TABLE "run_estimates" ADD COLUMN "estimated_seconds_low" integer;--> statement-breakpoint
ALTER TABLE "run_estimates" ADD COLUMN "estimated_seconds_high" integer;