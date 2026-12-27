import type { FirewallPolicies } from "@okouai/connectors/firewall-contracts";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "../../connector-domain.ts";
import type { PermissionDraftIntent } from "./permission-draft-intent.ts";

/** A drawer's edit intent and the grants it is saved against. */
export interface PermissionDrawerChanges {
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly initialPolicies: FirewallPolicies;
  readonly initialGrants: readonly PlatformUserPermissionGrant[];
  readonly intent: PermissionDraftIntent;
}

/** The catalog and grants from one read of the open drawer. */
export interface PermissionDrawerSnapshot {
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly grants: readonly PlatformUserPermissionGrant[];
}
