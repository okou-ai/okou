import { resolveFirewallMetadataPolicies } from "@okouai/connectors/firewall-metadata/policy";
import type {
  FirewallPolicies,
  FirewallPolicyValue,
} from "@okouai/connectors/firewall-types";
import type { ConnectorCatalogPermissionDetail } from "../../lib/api/domains/connectors";

export interface ConnectorPermissionInfo {
  readonly hasPolicyEntry: boolean;
  readonly permissions: readonly ConnectorCatalogPermissionDetail["permissions"][number][];
  readonly policies: Readonly<Record<string, FirewallPolicyValue>> | null;
  readonly unknownPolicy: FirewallPolicyValue | null;
}

export function connectorPermissionInfos(
  metadata: readonly ConnectorCatalogPermissionDetail[],
  storedPolicies: FirewallPolicies | null,
): ReadonlyMap<string, ConnectorPermissionInfo> {
  const resolved = resolveFirewallMetadataPolicies(storedPolicies, metadata);
  return new Map(
    metadata.map((detail) => {
      const policy = resolved?.[detail.connectorSlug];
      return [
        detail.connectorSlug,
        {
          hasPolicyEntry: policy !== undefined,
          permissions: detail.permissions,
          policies: policy?.policies ?? null,
          unknownPolicy:
            detail.supportsUnknownEndpoints === false
              ? null
              : (policy?.unknownPolicy ?? "allow"),
        },
      ];
    }),
  );
}
