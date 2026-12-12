CREATE TABLE "sandbox_nodes" (
	"run_id" uuid PRIMARY KEY NOT NULL,
	"node_id" uuid NOT NULL,
	"runner_generation" bigint NOT NULL,
	"runner_id" uuid NOT NULL,
	"targets" text[] NOT NULL,
	"pipe_id" text NOT NULL,
	"pipe_exp" integer NOT NULL,
	"claimed" boolean DEFAULT false NOT NULL,
	"lease_until" timestamp NOT NULL
);
--> statement-breakpoint
ALTER TABLE "sandbox_nodes" ADD CONSTRAINT "sandbox_nodes_run_id_active_agent_runs_run_id_fk" FOREIGN KEY ("run_id") REFERENCES "public"."active_agent_runs"("run_id") ON DELETE cascade ON UPDATE no action;