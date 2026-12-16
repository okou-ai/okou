CREATE TABLE "connector_catalog_versions" (
	"hash" text PRIMARY KEY NOT NULL,
	"created_at" timestamp DEFAULT now(),
	"retired_at" timestamp
);
--> statement-breakpoint
ALTER TABLE "connector_catalog" ADD COLUMN "pin_hash" text;--> statement-breakpoint
ALTER TABLE "connector_catalog" ADD CONSTRAINT "connector_catalog_pin_hash_connector_catalog_versions_hash_fk" FOREIGN KEY ("pin_hash") REFERENCES "public"."connector_catalog_versions"("hash") ON DELETE no action ON UPDATE no action;