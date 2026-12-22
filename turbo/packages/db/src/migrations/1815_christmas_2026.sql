CREATE TABLE "christmas_2026_claims" (
	"id" bigserial PRIMARY KEY NOT NULL,
	"request_id" uuid NOT NULL,
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"gift" integer NOT NULL,
	"claimed_at" timestamp with time zone NOT NULL,
	"invoice_id" text,
	"credits" integer,
	"expires_at" timestamp with time zone,
	CONSTRAINT "christmas_2026_claims_request_id_unique" UNIQUE("request_id"),
	CONSTRAINT "christmas_2026_claims_invoice_id_unique" UNIQUE("invoice_id"),
	CONSTRAINT "christmas_2026_gift" CHECK ("christmas_2026_claims"."gift" BETWEEN 1 AND 6),
	CONSTRAINT "christmas_2026_settlement" CHECK (num_nonnulls("christmas_2026_claims"."invoice_id","christmas_2026_claims"."credits","christmas_2026_claims"."expires_at") IN (0,3))
);
--> statement-breakpoint
CREATE TABLE "christmas_2026_launches" (
	"event_id" uuid PRIMARY KEY NOT NULL,
	"thread_id" uuid NOT NULL,
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"task" integer NOT NULL,
	"reserved_at" timestamp NOT NULL,
	"run_id" uuid,
	"accepted_at" timestamp,
	CONSTRAINT "christmas_2026_launches_thread_id_unique" UNIQUE("thread_id"),
	CONSTRAINT "christmas_2026_launches_run_id_unique" UNIQUE("run_id"),
	CONSTRAINT "christmas_2026_task" CHECK ("christmas_2026_launches"."task" BETWEEN 1 AND 6),
	CONSTRAINT "christmas_2026_acceptance" CHECK (("christmas_2026_launches"."run_id" IS NULL) = ("christmas_2026_launches"."accepted_at" IS NULL))
);
--> statement-breakpoint
CREATE TABLE "christmas_2026_orders" (
	"id" bigserial PRIMARY KEY NOT NULL,
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"customer_id" text NOT NULL,
	"issuance_id" uuid NOT NULL,
	"promotion_code_id" text,
	"issued_at" timestamp with time zone,
	"attempt" uuid NOT NULL,
	"category" text NOT NULL,
	"session_id" text,
	"reserved_until" timestamp NOT NULL,
	"paid_at" timestamp,
	CONSTRAINT "christmas_2026_orders_user_id_unique" UNIQUE("user_id"),
	CONSTRAINT "christmas_2026_orders_org_id_unique" UNIQUE("org_id"),
	CONSTRAINT "christmas_2026_orders_customer_id_unique" UNIQUE("customer_id"),
	CONSTRAINT "christmas_2026_orders_issuance_id_unique" UNIQUE("issuance_id"),
	CONSTRAINT "christmas_2026_orders_promotion_code_id_unique" UNIQUE("promotion_code_id"),
	CONSTRAINT "christmas_2026_orders_session_id_unique" UNIQUE("session_id"),
	CONSTRAINT "christmas_2026_promotion" CHECK (("christmas_2026_orders"."issued_at" IS NULL) = ("christmas_2026_orders"."promotion_code_id" IS NULL)),
	CONSTRAINT "christmas_2026_category" CHECK ("christmas_2026_orders"."category" IN ('topup','pro'))
);
--> statement-breakpoint
CREATE UNIQUE INDEX "christmas_2026_user_gift" ON "christmas_2026_claims" USING btree ("user_id","gift");--> statement-breakpoint
CREATE INDEX "christmas_2026_by_user" ON "christmas_2026_launches" USING btree ("user_id","task");