-- Drop the retired Pi route class. #54730 (a572280) removed its last reader:
-- from that commit on, every run_model_catalog statement lists its columns
-- explicitly and none names pi_route_class, while earlier APIs still select
-- it. The pi-route-class-reader-retired rollback floor pins a572280, so no
-- supported rollback target names the column. The table is tiny.
ALTER TABLE "run_model_catalog" DROP CONSTRAINT "chk_run_model_catalog_pi_route_class";--> statement-breakpoint
ALTER TABLE "run_model_catalog" DROP COLUMN "pi_route_class";