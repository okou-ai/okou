import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicies,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import type {
  ApplyUserPermissionGrant,
  UserPermissionGrantExpiresIn,
} from "@okouai/api-contracts/validators/user-permission-grants";
import {
  createPermissionDraftContext,
  resolvePermissionDraftPolicy,
  resolvePermissionDraftExpiration,
  resolvePermissionDraftUnknownPolicy,
  type PermissionDraftIntent,
} from "./permission-draft-intent.ts";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "../../connector-domain.ts";

/** Serialize the editor's resolved intent without expanding a second policy tree. */
export function connectorPermissionDraftChanges(args: {
  readonly connectorSlug: string;
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly initialPolicies: FirewallPolicies;
  readonly initialGrants: readonly PlatformUserPermissionGrant[];
  readonly intent: PermissionDraftIntent;
}) {
  const { metadata, intent: draft } = args;
  const context = createPermissionDraftContext(args);
  const base = draft.resetPending
    ? context.defaultResolver
    : context.initialResolver;
  // Key only the changes, preserving the policy records' order and uniqueness.
  const policyChanges: Record<string, ApplyUserPermissionGrant> = {};
  const expirationOnly: Record<string, UserPermissionGrantExpiresIn> = {};

  function collectChange(
    permission: string,
    before: FirewallPolicyValue,
    action: FirewallPolicyValue,
    expiresIn: UserPermissionGrantExpiresIn | undefined,
  ) {
    if (action === before) {
      if (action === "allow" && expiresIn) {
        expirationOnly[permission] = expiresIn;
      }
      return;
    }
    if (action === "ask") {
      throw new Error("User permission grants do not support ask");
    }
    policyChanges[permission] =
      action === "allow" && expiresIn
        ? { permission, action, expiresIn }
        : { permission, action };
  }

  for (const { name: permissionName } of metadata.permissions) {
    const params = { context, draft, permissionName };
    collectChange(
      permissionName,
      base.permission(permissionName),
      resolvePermissionDraftPolicy(params),
      resolvePermissionDraftExpiration(params),
    );
  }
  if (metadata.permissionType !== "tool") {
    collectChange(
      UNKNOWN_PERMISSION_GRANT,
      base.unknown(),
      resolvePermissionDraftUnknownPolicy({ context, draft }),
      draft.unknownExpiration,
    );
  }

  // Emit policy changes first, then renewals in saved grant order.
  const grants = Object.values(policyChanges);
  const initialGrants = draft.resetPending ? [] : args.initialGrants;
  const savedPermissions = new Set<string>();
  for (const grant of initialGrants) {
    const { permission } = grant;
    if (
      grant.connectorSlug !== args.connectorSlug ||
      !Object.hasOwn(expirationOnly, permission)
    ) {
      continue;
    }
    savedPermissions.add(permission);
    const expiresIn = expirationOnly[permission];
    if (
      grant.action === "allow" &&
      (expiresIn !== "always" || grant.expiresAt)
    ) {
      grants.push({ permission, action: "allow", expiresIn });
      delete expirationOnly[permission];
    }
  }

  // An inherited allow needs an explicit grant only for a finite duration.
  for (const [permission, expiresIn] of Object.entries(expirationOnly)) {
    if (!savedPermissions.has(permission) && expiresIn !== "always") {
      grants.push({ permission, action: "allow", expiresIn });
    }
  }
  return {
    mode: draft.resetPending ? ("replace" as const) : ("patch" as const),
    grants,
  };
}
