-- Only after the reader retirement is deployed and drained. Block unexpected dependencies.
DROP TABLE "marketing_content_grants" RESTRICT;--> statement-breakpoint
DROP TABLE "marketing_handoff_limits" RESTRICT;
