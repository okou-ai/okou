CREATE TABLE "node_stream_pairings" (
	"ticket_id" text PRIMARY KEY NOT NULL,
	"host_id" uuid NOT NULL,
	"generation" integer NOT NULL,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN "control_revocation" integer DEFAULT 0 NOT NULL;--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN "network_revocation" integer DEFAULT 0 NOT NULL;--> statement-breakpoint
ALTER TABLE "node_stream_pairings" ADD CONSTRAINT "node_stream_pairings_host_id_computer_use_hosts_id_fk" FOREIGN KEY ("host_id") REFERENCES "public"."computer_use_hosts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "node_stream_pairings_expiry" ON "node_stream_pairings" USING btree ("expires_at");