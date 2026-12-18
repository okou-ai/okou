import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { and, eq, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
} from "../../lib/db-structured-result";
import { env, optionalEnv } from "../../lib/env";
import type { ConnectorMember } from "./member-connector-selection";

// The API is promoted before the Runner that carries the new CLI.
export function connectorSkillPullReady() {
  return (
    env("ENV") !== "production" ||
    optionalEnv("RUNNER_CONNECTOR_SKILL_PULL_READY") === "true"
  );
}

export function connectorSkillsEnabled(features: FeatureSwitchContext) {
  return (
    connectorSkillPullReady() &&
    isFeatureEnabled(FeatureSwitchKey.OnDemandConnectorSkills, features)
  );
}

export function connectorSkillRollout(
  member: ConnectorMember,
  features?: FeatureSwitchContext,
) {
  if (features) {
    return connectorSkillsEnabled(features) ? sql`true` : sql`false`;
  }
  if (!connectorSkillPullReady()) {
    return sql`false`;
  }
  const key = FeatureSwitchKey.OnDemandConnectorSkills;
  // Standalone bootstrap runs in parallel with the member read. Resolve the
  // per-user override once in this statement without waiting for that read.
  const override = new QueryBuilder()
    .select({
      enabled:
        sql`${userFeatureSwitches.switches} -> ${key}::text = 'true'::jsonb`.mapWith(
          nullableDriverValueDecoder(pgBooleanDecoder),
        ),
    })
    .from(userFeatureSwitches)
    .where(
      and(
        eq(userFeatureSwitches.orgId, member.orgId),
        eq(userFeatureSwitches.userId, member.userId),
      ),
    );
  return sql`COALESCE((${override}), ${isFeatureEnabled(key, member)})`;
}
