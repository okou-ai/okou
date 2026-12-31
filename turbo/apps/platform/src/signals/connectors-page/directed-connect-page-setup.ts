import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { DirectedConnectPage } from "../../views/okou-page/directed-connect-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import {
  directedParams$,
  initializeDirectedConnectAccounts$,
} from "./directed-connect-slug.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";

export const setupDirectedConnectPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const connectorSlug = get(directedParams$)?.connectorSlug ?? "";
    set(subscribeBuiltinConnectorChanges$, signal);
    await set(initializeDirectedConnectAccounts$, signal);
    signal.throwIfAborted();
    set(updatePage$, createElement(DirectedConnectPage), "standalone");
    set(
      updateDocumentTitle$,
      i18n.t(
        ($) => {
          return $.connectors.directed.connectDocumentTitle;
        },
        { connector: connectorSlug },
      ),
    );
    await set(hideAppSkeleton$, signal);
  },
);
