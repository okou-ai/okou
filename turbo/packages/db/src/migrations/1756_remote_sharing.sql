CREATE TABLE "remote_member_grants" (
	"connection_id" uuid NOT NULL,
	"user_id" text NOT NULL,
	"service" text NOT NULL,
	"action" text NOT NULL,
	"expires_at" timestamp,
	CONSTRAINT "remote_member_grants_connection_id_user_id_service_pk" PRIMARY KEY("connection_id","user_id","service"),
	CONSTRAINT "remote_member_service" CHECK ("remote_member_grants"."service" IN ('exec','fs','forward','desktop')),
	CONSTRAINT "remote_member_action" CHECK ("remote_member_grants"."action" IN ('allow','deny','ask') AND ("remote_member_grants"."action" = 'allow' OR "remote_member_grants"."expires_at" IS NULL))
);
--> statement-breakpoint
CREATE TABLE "remote_pipes" (
	"pipe_id" text PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"owner_id" text NOT NULL,
	"connection_id" uuid NOT NULL,
	"services" text[] NOT NULL,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
CREATE TABLE "remote_shares" (
	"connection_id" uuid PRIMARY KEY NOT NULL,
	"organization" boolean NOT NULL,
	"members" text[] NOT NULL,
	CONSTRAINT "remote_share_audience" CHECK ("remote_shares"."organization" = (cardinality("remote_shares"."members") = 0))
);
--> statement-breakpoint
ALTER TABLE "remote_member_grants" ADD CONSTRAINT "remote_member_grants_share_fk" FOREIGN KEY ("connection_id") REFERENCES "public"."remote_shares"("connection_id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "remote_shares" ADD CONSTRAINT "remote_shares_connection_id_computer_use_hosts_id_fk" FOREIGN KEY ("connection_id") REFERENCES "public"."computer_use_hosts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "remote_pipes_connection" ON "remote_pipes" USING btree ("connection_id","user_id");--> statement-breakpoint
CREATE INDEX "remote_pipes_member" ON "remote_pipes" USING btree ("org_id","user_id");--> statement-breakpoint
CREATE INDEX "remote_pipes_expiry" ON "remote_pipes" USING btree ("expires_at");