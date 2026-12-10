-- Drop retired agent_run_callbacks storage that no serving or rollback-eligible
-- API reads or writes. #54975 stopped every production read and write of
-- agent_run_callbacks, and this migration removes the table together with the
-- remaining deleteThreadlessRunHistorySql cleanup reference. Production
-- rollback enforcement pins this migration commit so earlier APIs cannot serve
-- after contraction.
-- RESTRICT fails instead of silently dropping an unexpected dependent object.
DROP TABLE "agent_run_callbacks" RESTRICT;
