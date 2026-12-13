import { sql } from "drizzle-orm";
import {
  check,
  foreignKey,
  index,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import { computerUseHostColumns } from "../columns/computer-use-host";
import { remoteDevices } from "./remote-device";
export type { ComputerUsePermissions } from "@okouai/db/jsonb-contracts/computer-use-host";

export const computerUseHosts = pgTable(
  "computer_use_hosts",
  { ...computerUseHostColumns(), remoteDeviceId: uuid("remote_device_id") },
  (table) => {
    return [
      foreignKey({
        name: "computer_use_hosts_remote_device_owner_fk",
        columns: [table.remoteDeviceId, table.orgId, table.userId],
        foreignColumns: [
          remoteDevices.id,
          remoteDevices.orgId,
          remoteDevices.userId,
        ],
      }).onDelete("restrict"),
      index("idx_computer_use_hosts_remote_device").on(table.remoteDeviceId),
      uniqueIndex("idx_computer_use_hosts_active_installation")
        .on(table.orgId, table.userId, table.installationId)
        .where(sql`installation_id IS NOT NULL AND revoked_at IS NULL`),
      uniqueIndex("idx_computer_use_hosts_gateway_credential_hash")
        .on(table.gatewayCredentialHash)
        .where(sql`gateway_credential_hash IS NOT NULL AND revoked_at IS NULL`),
      index("idx_computer_use_hosts_org_user").on(table.orgId, table.userId),
    ];
  },
);

export const computerUseAuthorizationRequests = pgTable(
  "computer_use_authorization_requests",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    requestTokenHash: text("request_token_hash").notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    runId: uuid("run_id").notNull(),
    source: text("source").notNull(),
    chatThreadId: uuid("chat_thread_id"),
    slackConnectionId: uuid("slack_connection_id"),
    slackChannelId: text("slack_channel_id"),
    slackThreadTs: text("slack_thread_ts"),
    teamsConnectionId: uuid("teams_connection_id"),
    teamsConversationId: text("teams_conversation_id"),
    teamsThreadId: text("teams_thread_id"),
    expiresAt: timestamp("expires_at").notNull(),
    completedAt: timestamp("completed_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_computer_use_auth_requests_token_hash").on(
        table.requestTokenHash,
      ),
      index("idx_computer_use_auth_requests_org_user").on(
        table.orgId,
        table.userId,
      ),
      index("idx_computer_use_auth_requests_expires").on(table.expiresAt),
      check(
        "computer_use_auth_requests_source_check",
        sql`source IN ('chat', 'slack', 'teams')`,
      ),
      check(
        "computer_use_auth_requests_scope_check",
        sql`(
          source = 'chat'
          AND chat_thread_id IS NOT NULL
          AND slack_connection_id IS NULL
          AND slack_channel_id IS NULL
          AND slack_thread_ts IS NULL
          AND teams_connection_id IS NULL
          AND teams_conversation_id IS NULL
          AND teams_thread_id IS NULL
        ) OR (
          source = 'slack'
          AND chat_thread_id IS NULL
          AND slack_connection_id IS NOT NULL
          AND slack_channel_id IS NOT NULL
          AND slack_thread_ts IS NOT NULL
          AND teams_connection_id IS NULL
          AND teams_conversation_id IS NULL
          AND teams_thread_id IS NULL
        ) OR (
          source = 'teams'
          AND chat_thread_id IS NULL
          AND slack_connection_id IS NULL
          AND slack_channel_id IS NULL
          AND slack_thread_ts IS NULL
          AND teams_connection_id IS NOT NULL
          AND teams_conversation_id IS NOT NULL
          AND teams_thread_id IS NOT NULL
        )`,
      ),
    ];
  },
);
