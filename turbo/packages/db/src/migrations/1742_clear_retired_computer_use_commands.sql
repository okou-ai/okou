-- Remote Shell Release 3a. Release 2 removed every writer of the legacy Desktop
-- command queue, and Release 3a removes its last readers: the hourly
-- screenshot/retention cleanup and the device-deletion branches. The command
-- and command-audit host_id foreign keys to computer_use_hosts have no ON
-- DELETE action, so any row left behind would block deleting its device until
-- Release 3b drops both tables. The cleanup never retires queued or running
-- commands, so empty both tables here. Only completed commands could carry a
-- stored screenshot, and Release 3a ships after the cleanup has retired them.
DELETE FROM computer_use_command_audit_events;
--> statement-breakpoint
DELETE FROM computer_use_commands;
