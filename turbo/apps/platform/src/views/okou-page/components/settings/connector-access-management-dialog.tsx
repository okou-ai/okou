import { useGet, useLastLoadable } from "ccstate-react";
import { sidebarSection$ } from "../../../../signals/route.ts";
import { sidebarBuiltins$ } from "../../../../signals/okou-page/workspace-directory.ts";
import { relatedCatalogItems$ } from "../../../../signals/okou-page/settings/connectors.ts";
import { managedConnectorAccessSlug$ } from "../../../../signals/okou-page/settings/connector-access-management.ts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { authenticatedSessionKey$ } from "../../../../signals/auth.ts";
import { PermissionsDialog } from "./permissions-dialog.tsx";

export function ConnectorAccessManagementDialog() {
  const slug = useGet(managedConnectorAccessSlug$);
  return slug ? <AccessDialog connectorSlug={slug} /> : null;
}

function AccessDialog({
  connectorSlug,
}: {
  readonly connectorSlug: ConnectorSlug;
}) {
  const owner = useGet(authenticatedSessionKey$);
  const section = useGet(sidebarSection$);
  const items = useLastLoadable(
    section === "connectors" ? sidebarBuiltins$ : relatedCatalogItems$,
  );
  if (items.state !== "hasData") {
    return null;
  }
  const connectorLabel =
    items.data.find((connector) => {
      return connector.slug === connectorSlug;
    })?.label ?? connectorSlug;
  return (
    <PermissionsDialog
      scopeKey={`${owner}:${connectorSlug}`}
      connectorSlug={connectorSlug}
      connectorLabel={connectorLabel}
    />
  );
}
