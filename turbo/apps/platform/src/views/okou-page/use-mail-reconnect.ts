import type {
  MailDraft,
  MailProvider,
} from "@okouai/api-contracts/contracts/mail";
import { useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";

import { connectorCatalogItemBySlug } from "../../signals/external/connectors.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail } from "../../signals/okou-page/settings/connectors.ts";
import { connectBuiltinConnectorOAuthAuthCodeAndContinue$ } from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { detach, Reason } from "../../signals/utils.ts";

// Read the selected provider entry without loading the full connector catalog.
const catalogItems = Object.freeze({
  gmail: connectorCatalogItemBySlug("gmail"),
  "google-gmail-mcp": connectorCatalogItemBySlug("google-gmail-mcp"),
  outlook: connectorCatalogItemBySlug("outlook-mail"),
});

export function useMailConnector(source: MailProvider | "google-gmail-mcp") {
  const item = useLastResolved(catalogItems[source]);
  const slug = source === "outlook" ? "outlook-mail" : source;
  return item?.slug === slug ? item : null;
}

/** The draft re-reads itself from the resulting connector change. */
export function useMailReconnect(draft: MailDraft | null) {
  const connectionId = draft?.reconnectConnectionId;
  const connector = useMailConnector(
    draft?.provider === "gmail"
      ? (draft.connectorSlug ?? "gmail")
      : (draft?.provider ?? "gmail"),
  );
  const [connection, connect] = useLoadableSet(
    connectBuiltinConnectorOAuthAuthCodeAndContinue$,
  );
  const signal = useViewSignal();
  const authMethod = connector
    ? getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(connector)
    : null;
  const reconnecting = connection.state === "loading";

  return {
    connectorIcon: connector?.icon,
    reconnecting,
    reconnectDisabled:
      !connectionId || !connector || !authMethod || reconnecting,
    reconnect() {
      if (!connectionId || !connector || !authMethod || reconnecting) {
        return;
      }
      detach(
        connect(
          {
            connectorSlug: connector.slug,
            method: authMethod,
            origin: { kind: "none" },
            options: {
              connectorLabel: connector.label,
              connectorIcon: connector.icon,
              recoveryConnector: connector,
              account: { intent: "reconnect", connectionId },
            },
          },
          signal,
        ),
        Reason.DomCallback,
      );
    },
  };
}
