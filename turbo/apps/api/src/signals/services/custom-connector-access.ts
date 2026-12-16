import { computed } from "ccstate";
import { eq, isNull, or, inArray, type SQLWrapper } from "drizzle-orm";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { userFeatureSwitchContext } from "./feature-switches.service";

export function customConnectorSharing(scope: {
  orgId: string;
  userId: string;
}) {
  return computed(async (get) => {
    return isFeatureEnabled(
      FeatureSwitchKey.CustomConnectorSharing,
      await get(userFeatureSwitchContext(scope.orgId, scope.userId)),
    );
  });
}

// Enforce saved privacy independently of rollout state, including on rollback.
export function customConnectorVisibleTo(userId: string | SQLWrapper) {
  return or(
    isNull(orgCustomConnectors.accessMode),
    inArray(orgCustomConnectors.accessMode, ["viewer", "editor"]),
    eq(orgCustomConnectors.createdBy, userId),
  );
}

export function connectorAccess(
  row: {
    createdBy: string;
    accessMode?: typeof orgCustomConnectors.$inferSelect.accessMode;
  },
  userId: string,
  sharing: boolean,
) {
  if (!sharing) {
    return row.accessMode ? ({ definitionReadOnly: true } as const) : {};
  }
  return {
    access: {
      mode: row.accessMode ?? "viewer",
      owner: row.createdBy === userId,
    },
  } as const;
}
