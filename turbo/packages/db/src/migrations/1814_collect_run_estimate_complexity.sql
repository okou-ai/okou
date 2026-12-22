CREATE TYPE "public"."run_estimate_complexity" AS ENUM('low', 'medium', 'high');--> statement-breakpoint
ALTER TABLE "run_estimates" ADD COLUMN "research_complexity" "run_estimate_complexity";--> statement-breakpoint
ALTER TABLE "run_estimates" ADD COLUMN "production_complexity" "run_estimate_complexity";