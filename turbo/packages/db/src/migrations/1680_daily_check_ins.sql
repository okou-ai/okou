CREATE TABLE "daily_check_ins" (
	"id" bigserial PRIMARY KEY NOT NULL,
	"request_id" uuid NOT NULL,
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"utc_day" date NOT NULL,
	"source" text NOT NULL,
	CONSTRAINT "daily_check_ins_source_check" CHECK ("daily_check_ins"."source" IN ('app', 'legacy'))
);
--> statement-breakpoint
CREATE UNIQUE INDEX "uq_daily_check_ins_user_day" ON "daily_check_ins" USING btree ("user_id","utc_day");--> statement-breakpoint
CREATE INDEX "idx_daily_check_ins_source_id" ON "daily_check_ins" USING btree ("source","id");