import { useGet, useSet } from "ccstate-react";
import type {
  createConnectorPermissionsSignals,
  ConnectorPermissionsTarget,
} from "../../../../signals/okou-page/settings/connector-permissions.ts";
import { connectorAccountTargetKey } from "../../../../signals/okou-page/connector-accounts.ts";
import { authenticatedSessionKey$ } from "../../../../signals/auth.ts";
import { PermissionsDialog } from "./permissions-dialog.tsx";

export function ConnectorPermissionsDialog({
  entry,
  signals,
}: {
  readonly entry: ConnectorPermissionsTarget;
  readonly signals: ReturnType<typeof createConnectorPermissionsSignals>;
}) {
  const bindDialog = useSet(signals.bindDialog$);
  const initialFocus = useSet(signals.initialFocus$);
  const owner = useGet(authenticatedSessionKey$);
  return (
    <PermissionsDialog
      dialogRef={bindDialog}
      initialFocus={initialFocus}
      scopeKey={`${owner}:${connectorAccountTargetKey(entry.target)}`}
      connectorSlug={entry.target.connectorSlug}
      connectorLabel={entry.label}
      session={signals.permissionDrawer}
    />
  );
}
