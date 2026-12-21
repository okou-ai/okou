import { isFeatureEnabled } from "@okouai/core/feature-switch";
import type { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { and, eq, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
} from "../../lib/db-structured-result";

export function memberFeatureRollout(
  member: { readonly orgId: string; readonly userId: string },
  key:
    | FeatureSwitchKey.OnDemandConnectorSkills
    | FeatureSwitchKey.ForYouInnerVoice,
) {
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
