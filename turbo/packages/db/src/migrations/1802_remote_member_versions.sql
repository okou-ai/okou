CREATE TABLE "remote_member_versions" (
	"connection_id" uuid NOT NULL,
	"user_id" text NOT NULL,
	"member_id" uuid DEFAULT gen_random_uuid() NOT NULL,
	"control" integer DEFAULT 0 NOT NULL,
	"network" integer DEFAULT 0 NOT NULL,
	CONSTRAINT "remote_member_versions_connection_id_user_id_pk" PRIMARY KEY("connection_id","user_id")
);
--> statement-breakpoint
ALTER TABLE "remote_member_versions" ADD CONSTRAINT "remote_member_versions_share_fk" FOREIGN KEY ("connection_id") REFERENCES "public"."remote_shares"("connection_id") ON DELETE cascade ON UPDATE no action;