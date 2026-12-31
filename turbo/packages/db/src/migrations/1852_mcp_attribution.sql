CREATE TABLE "mcp_attribution" (
	"user_id" text NOT NULL,
	"stage" text NOT NULL,
	"client_id_hash" text NOT NULL,
	"recorded_at" timestamp with time zone NOT NULL,
	CONSTRAINT "mcp_attribution_user_id_stage_pk" PRIMARY KEY("user_id","stage")
);
