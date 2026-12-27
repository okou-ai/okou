import { useGet, useSet } from "ccstate-react";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { authenticatedSessionKey$ } from "../../../../signals/auth.ts";
import {
  connectorDialogFocus,
  connectorPermissionDrawer,
} from "../../../../signals/okou-page/settings/connector-permissions.ts";
import { PermissionsDialog } from "./permissions-dialog.tsx";

export function ConnectorAccessManagementDialog({
  connectorSlug,
  connectorLabel,
}: {
  readonly connectorSlug: ConnectorSlug;
  readonly connectorLabel: string;
}) {
  const owner = useGet(authenticatedSessionKey$);
  const bindDialog = useSet(connectorDialogFocus.bindDialog$);
  const initialFocus = useSet(connectorDialogFocus.initialFocus$);
  return (
    <PermissionsDialog
      dialogRef={bindDialog}
      initialFocus={initialFocus}
      scopeKey={`${owner}:${connectorSlug}`}
      connectorSlug={connectorSlug}
      connectorLabel={connectorLabel}
      session={connectorPermissionDrawer}
    />
  );
}
