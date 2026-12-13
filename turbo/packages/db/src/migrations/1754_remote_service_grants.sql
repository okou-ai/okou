CREATE TABLE "remote_service_grants" (
	"connection_id" uuid NOT NULL,
	"service" text NOT NULL,
	"action" text NOT NULL,
	"expires_at" timestamp,
	CONSTRAINT "remote_service_grants_connection_id_service_pk" PRIMARY KEY("connection_id","service"),
	CONSTRAINT "remote_service_grants_service" CHECK ("remote_service_grants"."service" IN ('exec','fs','forward','desktop')),
	CONSTRAINT "remote_service_grants_action" CHECK ("remote_service_grants"."action" IN ('allow','deny','ask')),
	CONSTRAINT "remote_service_grants_expiry" CHECK ("remote_service_grants"."action" = 'allow' OR "remote_service_grants"."expires_at" IS NULL)
);
--> statement-breakpoint
ALTER TABLE "remote_service_grants" ADD CONSTRAINT "remote_service_grants_connection_id_computer_use_hosts_id_fk" FOREIGN KEY ("connection_id") REFERENCES "public"."computer_use_hosts"("id") ON DELETE cascade ON UPDATE no action;