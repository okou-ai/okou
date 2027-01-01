import type { Computed } from "ccstate";
import type { ScopeDiffResponse } from "@okouai/api-contracts/contracts/connector-schemas";
import type {
  ConnectorAccountConnection,
  ConnectorAccountMutationIntent,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type {
  PublicConnectorCatalogConnectItem,
  PublicConnectorCatalogStatusItem,
  PublicConnectorCatalogPermissionDetail,
} from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorPermissions } from "@okouai/api-contracts/contracts/connector-permissions";

export type PlatformConnectorConnectionStatus =
  "not-connected" | "connected" | "scope-mismatch" | "reconnect-required";
type PlatformConnectorConnection = ConnectorAccountConnection;

/** Active UI state derived from canonical accounts, never catalog wire status. */
export interface BuiltinConnectorAccountView {
  readonly connected: boolean;
  readonly connection: PlatformConnectorConnection | null;
  readonly connectionStatus: PlatformConnectorConnectionStatus | undefined;
  readonly scopeDiff$?: Computed<Promise<ScopeDiffResponse>>;
  readonly scopeMismatch: boolean | undefined;
  readonly authMethodSupportsRefresh: boolean | undefined;
  readonly tokenExpiresAt: string | null;
}
export type PlatformConnectorCatalogStatusItem =
  PublicConnectorCatalogStatusItem & BuiltinConnectorAccountView;
export type PlatformConnectorCatalogConnectItem =
  PublicConnectorCatalogConnectItem & BuiltinConnectorAccountView;
export type PlatformConnectorPermissionMetadata =
  PublicConnectorCatalogPermissionDetail;
export type PlatformUserPermissionGrant =
  ConnectorPermissions["grants"][number] & { readonly connectorSlug: string };
export type PlatformConnectorAccountMutationIntent = Extract<
  ConnectorAccountMutationIntent,
  { readonly intent: "add" | "reconnect" }
>;
