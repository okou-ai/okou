import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicies,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import {
  permissionGrantsToFirewallPolicies,
  resolveFirewallMetadataPolicies,
} from "@okouai/connectors/firewall-metadata/policy";
import type { ApplyConnectorPermissions } from "@okouai/api-contracts/contracts/connector-permissions";
import { now } from "../lib/time.ts";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "./connector-domain.ts";

export function supportsUnknownEndpoints(
  metadata: PlatformConnectorPermissionMetadata,
): boolean {
  return metadata.permissionType !== "tool";
}

// Bind edits to the catalog that was displayed, even if it changes before save.
export function permissionGrantTarget(
  metadata: PlatformConnectorPermissionMetadata,
) {
  return {
    target: { kind: "builtin" as const, connectorSlug: metadata.connectorSlug },
    ...(metadata.permissionType
      ? { permissionType: metadata.permissionType }
      : {}),
  };
}

export function permissionChangeRequiresVerification(
  changes: Pick<ApplyConnectorPermissions, "mode" | "grants">,
): boolean {
  return (
    changes.mode === "replace" ||
    changes.grants.some((grant) => {
      return grant.action === "allow";
    })
  );
}

export function isActiveUserPermissionGrant(
  grant: Pick<PlatformUserPermissionGrant, "expiresAt">,
  checkedAtMs = now(),
): boolean {
  if (grant.expiresAt === null) {
    return true;
  }
  const expiresAtMs = Date.parse(grant.expiresAt);
  return Number.isFinite(expiresAtMs) && expiresAtMs > checkedAtMs;
}

function activeUserPermissionGrants(
  grants: readonly PlatformUserPermissionGrant[],
  checkedAtMs = now(),
): readonly PlatformUserPermissionGrant[] {
  return grants.filter((grant) => {
    return isActiveUserPermissionGrant(grant, checkedAtMs);
  });
}

function userPermissionGrantsToActiveFirewallPolicies(
  grants: readonly PlatformUserPermissionGrant[],
): FirewallPolicies | null {
  return permissionGrantsToFirewallPolicies(
    activeUserPermissionGrants(grants, now()),
  );
}

export function activeUserPermissionGrantSnapshot(
  grants: readonly PlatformUserPermissionGrant[],
): {
  readonly grants: readonly PlatformUserPermissionGrant[];
  readonly policies: FirewallPolicies | null;
} {
  const activeGrants = activeUserPermissionGrants(grants, now());
  return {
    grants: activeGrants,
    policies: permissionGrantsToFirewallPolicies(activeGrants),
  };
}

export function resolveActiveUserPermissionGrantPolicy(
  grants: readonly PlatformUserPermissionGrant[],
  metadata: PlatformConnectorPermissionMetadata,
  permission: string,
): FirewallPolicyValue | undefined {
  const policies = resolveFirewallMetadataPolicies(
    userPermissionGrantsToActiveFirewallPolicies(grants),
    [metadata],
  )?.[metadata.connectorSlug];
  return permission === UNKNOWN_PERMISSION_GRANT
    ? policies?.unknownPolicy
    : policies?.policies[permission];
}
