import type { Command, Computed } from "ccstate";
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
  readonly owner: symbol;
  readonly metadata: PlatformConnectorPermissionMetadata;
  /** A read-only drawer has no editable grants. */
  readonly grants: readonly PlatformUserPermissionGrant[] | null;
}

export interface PermissionDrawerSession {
  readonly snapshot$: Computed<Promise<PermissionDrawerSnapshot | null>>;
  /** `false` keeps the drawer open, as when verification is dismissed. */
  readonly save$: Command<
    Promise<boolean>,
    [PermissionDrawerChanges, AbortSignal]
  >;
  readonly close$: Command<void, []>;
}
