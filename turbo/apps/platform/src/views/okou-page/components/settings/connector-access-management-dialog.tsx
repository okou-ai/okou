import { useGet } from "ccstate-react";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { authenticatedSessionKey$ } from "../../../../signals/auth.ts";
import { PermissionsDialog } from "./permissions-dialog.tsx";

export function ConnectorAccessManagementDialog({
  connectorSlug,
  connectorLabel,
}: {
  readonly connectorSlug: ConnectorSlug;
  readonly connectorLabel: string;
}) {
  const owner = useGet(authenticatedSessionKey$);
  return (
    <PermissionsDialog
      scopeKey={`${owner}:${connectorSlug}`}
      connectorSlug={connectorSlug}
      connectorLabel={connectorLabel}
    />
  );
}
