CREATE TABLE "mcp_elicitations" (
	"id" uuid PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"connection_id" uuid NOT NULL,
	"encrypted_invocation" text NOT NULL,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
ALTER TABLE "mcp_elicitations" ADD CONSTRAINT "mcp_elicitations_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "mcp_elicitations_expires_at_idx" ON "mcp_elicitations" USING btree ("expires_at");--> statement-breakpoint
CREATE INDEX "mcp_elicitations_chat_thread_id_idx" ON "mcp_elicitations" USING btree ("chat_thread_id");