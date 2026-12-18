import {
  boolean,
  integer,
  jsonb,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import type {
  ComputerUseHostPersonalSkills,
  ComputerUseIrohTransport,
  ComputerUsePermissions,
  ComputerUseSupportedCapabilities,
} from "@okouai/db/jsonb-contracts/computer-use-host";

/** Shared by physical DDL and the session-only application mapping. */
export function computerUseHostColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    installationId: uuid("installation_id"),
    // Existing installations and older API versions have no assigned plan slot.
    planSlot: integer("plan_slot"),
    displayName: text("display_name").notNull(),
    nameCustomized: boolean("name_customized").default(false).notNull(),
    accessAllowed: boolean("access_allowed").default(false).notNull(),
    accessExpiresAt: timestamp("access_expires_at"),
    sessionId: text("session_id"),
    sessionValidatedAt: timestamp("session_validated_at"),
    nodeCredentialHash: text("gateway_credential_hash"),
    connectionGeneration: integer("connection_generation").default(0).notNull(),
    controlRevocation: integer("control_revocation").default(0).notNull(),
    networkRevocation: integer("network_revocation").default(0).notNull(),
    appVersion: text("app_version").notNull(),
    osVersion: text("os_version").notNull(),
    supportedCapabilities: jsonb("supported_capabilities")
      .$type<ComputerUseSupportedCapabilities>()
      .default([])
      .notNull(),
    permissions: jsonb("permissions")
      .$type<ComputerUsePermissions>()
      .default({ accessibility: false, screenRecording: false })
      .notNull(),
    livenessMode: text("liveness_mode")
      .$type<"heartbeat" | "presence" | "presence-only">()
      .default("heartbeat")
      .notNull(),
    status: text("status").default("online").notNull(),
    lastSeenAt: timestamp("last_seen_at").defaultNow().notNull(),
    localPort: integer("local_port"),
    localToken: text("local_token"),
    irohTransport: jsonb("iroh_transport").$type<ComputerUseIrohTransport>(),
    personalSkills: jsonb("personal_skills")
      .$type<ComputerUseHostPersonalSkills>()
      .default([])
      .notNull(),
    personalSkillsHash: text("personal_skills_hash"),
    personalSkillsRevision: integer("personal_skills_revision")
      .default(0)
      .notNull(),
    personalSkillsSyncedAt: timestamp("personal_skills_synced_at"),
    revokedAt: timestamp("revoked_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}
