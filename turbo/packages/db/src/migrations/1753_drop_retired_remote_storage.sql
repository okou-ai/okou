-- Only after the storage-independent API has replaced all earlier readers.
-- Remove the two references on live connections without touching their grants.
ALTER TABLE "computer_use_hosts"
  DROP CONSTRAINT "computer_use_hosts_remote_device_owner_fk",
  DROP COLUMN "remote_device_id";--> statement-breakpoint
ALTER TABLE "phone_use_devices"
  DROP CONSTRAINT "phone_use_devices_remote_device_owner_fk",
  DROP COLUMN "remote_device_id";--> statement-breakpoint
-- One restricted drop permits references within the retired set only.
DROP TABLE
  "chat_thread_ssh_access_overrides",
  "chat_thread_vnc_access_overrides",
  "org_custom_connector_cloudflare_bindings",
  "cloudflare_access_configs",
  "remote_devices",
  "ssh_authorizations",
  "ssh_connection_observations",
  "ssh_connections",
  "ssh_credentials",
  "tailscale_configs",
  "vnc_authorizations",
  "vnc_connection_observations",
  "vnc_connections",
  "vnc_credentials" RESTRICT;
