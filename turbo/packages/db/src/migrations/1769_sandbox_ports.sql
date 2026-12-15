CREATE TABLE "sandbox_ports" (
	"run_id" uuid NOT NULL,
	"port" integer NOT NULL,
	"node_id" uuid NOT NULL,
	"runner_generation" bigint NOT NULL,
	"runner_id" uuid NOT NULL,
	"pipe_id" text NOT NULL,
	"pipe_exp" integer NOT NULL,
	"claimed" boolean NOT NULL,
	"lease_until" timestamp NOT NULL,
	CONSTRAINT "sandbox_ports_run_id_port_pk" PRIMARY KEY("run_id","port")
);
--> statement-breakpoint
ALTER TABLE "chat_events" ADD COLUMN "source_node_access" boolean;--> statement-breakpoint
ALTER TABLE "sandbox_ports" ADD CONSTRAINT "sandbox_ports_run_id_active_agent_runs_run_id_fk" FOREIGN KEY ("run_id") REFERENCES "public"."active_agent_runs"("run_id") ON DELETE cascade ON UPDATE no action;