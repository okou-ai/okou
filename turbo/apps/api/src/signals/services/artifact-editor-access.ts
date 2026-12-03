import {
  and,
  eq,
  exists,
  inArray,
  isNull,
  ne,
  notLike,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  getStaffOrgRolloutDigests,
  isFeatureEnabled,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  ArtifactShareRole,
  ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import { artifacts } from "@okouai/db/schema/artifact";
import {
  artifactEditorVisits,
  artifactShares,
} from "@okouai/db/schema/artifact-share";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { ORG_SENTINEL_USER_ID } from "./feature-switch-scope";
import { pgBooleanDecoder } from "../../lib/db-structured-result";

export interface ArtifactEditorIdentity {
  readonly userId: string;
  readonly orgId?: string;
}

const key = FeatureSwitchKey.ArtifactSharingRoles;
const rollout = getStaffOrgRolloutDigests(key);

/** Evaluate the resource workspace's switch, including for anonymous link visitors. */
export function artifactSharingRolesEnabled() {
  const fallback =
    isFeatureEnabled(key, {}) ||
    (rollout.length > 0 &&
      inArray(
        sql`encode(sha256(convert_to(${artifacts.orgId}, 'UTF8')), 'hex')`,
        rollout,
      ));
  const override = new QueryBuilder()
    .select({ value: sql`(${userFeatureSwitches.switches}->>${key})::boolean` })
    .from(userFeatureSwitches)
    .where(
      and(
        eq(userFeatureSwitches.orgId, artifacts.orgId),
        eq(userFeatureSwitches.userId, ORG_SENTINEL_USER_ID),
      ),
    );
  return sql`coalesce((${override}), ${fallback})`.mapWith(pgBooleanDecoder);
}

function workspaceEditorAudience(orgId: string) {
  return and(
    eq(artifacts.orgId, orgId),
    eq(artifacts.visibility, "organization"),
    eq(artifacts.organizationRole, "editor"),
  );
}

/** Start a library search from indexed grants before checking each original's current access. */
export function artifactEditorLibraryCandidates(identity: {
  userId: string;
  orgId: string;
}) {
  const db = new QueryBuilder();
  const invited = db
    .select({ id: artifactShares.artifactId })
    .from(artifactShares)
    .where(
      and(
        eq(artifactShares.userId, identity.userId),
        eq(artifactShares.role, "editor"),
      ),
    );
  const visited = db
    .select({ id: artifactEditorVisits.artifactId })
    .from(artifactEditorVisits)
    .where(
      and(
        eq(artifactEditorVisits.userId, identity.userId),
        eq(artifactEditorVisits.orgId, identity.orgId),
      ),
    );
  const workspace = db
    .select({ id: artifacts.id })
    .from(artifacts)
    .where(
      and(isNull(artifacts.deletedAt), workspaceEditorAudience(identity.orgId)),
    );
  return invited.unionAll(visited).unionAll(workspace);
}

/** Use the same audience rule at discovery, listing and the final conditional write. */
export function artifactEditorAccess(
  identity: ArtifactEditorIdentity | null,
  library = false,
) {
  const db = new QueryBuilder();
  const seen =
    library && identity?.orgId
      ? exists(
          db
            .select({ id: artifactEditorVisits.artifactId })
            .from(artifactEditorVisits)
            .where(
              and(
                eq(artifactEditorVisits.artifactId, artifacts.id),
                eq(artifactEditorVisits.userId, identity.userId),
                eq(artifactEditorVisits.orgId, identity.orgId),
              ),
            ),
        )
      : undefined;
  const workspace = identity?.orgId
    ? workspaceEditorAudience(identity.orgId)
    : undefined;
  const invited = identity
    ? and(
        ne(artifacts.visibility, "public"),
        exists(
          db
            .select({ id: artifactShares.artifactId })
            .from(artifactShares)
            .where(
              and(
                eq(artifactShares.artifactId, artifacts.id),
                eq(artifactShares.orgId, artifacts.orgId),
                eq(artifactShares.userId, identity.userId),
                eq(artifactShares.role, "editor"),
              ),
            ),
        ),
      )
    : undefined;
  return and(
    isNull(artifacts.deletedAt),
    notLike(artifacts.logicalKey, "shared-thread:%"),
    artifactSharingRolesEnabled(),
    or(
      !library && identity?.orgId
        ? and(
            eq(artifacts.orgId, identity.orgId),
            eq(artifacts.authorUserId, identity.userId),
          )
        : undefined,
      and(
        eq(artifacts.visibility, "public"),
        eq(artifacts.publicRole, "editor"),
        seen,
      ),
      workspace,
      invited,
    ),
  );
}

export function audienceRoleChanges(
  visibility: ArtifactVisibilityValue,
  role?: ArtifactShareRole,
) {
  return {
    visibility,
    ...(visibility === "organization" && role !== undefined
      ? { organizationRole: role }
      : {}),
    // Even a legacy client entering public mode starts a new view-only link audience.
    publicRole:
      visibility === "public"
        ? sql`case when ${artifacts.visibility} = 'public' then ${role ?? artifacts.publicRole} else 'viewer' end`
        : ("viewer" as const),
  };
}

export function currentAudienceRole() {
  return sql`case when ${artifacts.visibility} = 'public' then ${artifacts.publicRole}
    when ${artifacts.visibility} = 'organization' then ${artifacts.organizationRole} else 'viewer' end`.mapWith(
    artifacts.publicRole,
  );
}
