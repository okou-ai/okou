ALTER TABLE "computer_use_hosts" ADD COLUMN "iroh_transport" jsonb;--> statement-breakpoint
ALTER TABLE "sandbox_nodes" ADD COLUMN "iroh_transport" jsonb;--> statement-breakpoint
ALTER TABLE "sandbox_ports" ADD COLUMN "iroh_transport" jsonb;