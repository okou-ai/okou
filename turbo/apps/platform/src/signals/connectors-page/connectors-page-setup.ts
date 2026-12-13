import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { ConnectorsPage } from "../../views/okou-page/connectors-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { resetConnectorAccountDialogs$ } from "../okou-page/settings/connector-account-dialogs.ts";
import { setupRemoteNetworkEditor$ } from "../remote-network-page-setup.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";
import { openLinkedCustomConnector$ } from "../okou-page/settings/custom-connectors.ts";

export const setupConnectorsPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(subscribeBuiltinConnectorChanges$, signal);
    set(resetConnectorAccountDialogs$);
    const networkInitialization = set(setupRemoteNetworkEditor$, signal);
    const customInitialization = set(openLinkedCustomConnector$, signal);
    set(updatePage$, createElement(ConnectorsPage), "sidebar");
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.connectors.catalog.title;
      }),
    );
    await Promise.all([networkInitialization, customInitialization]);
    signal.throwIfAborted();
    await set(hideAppSkeleton$, signal);
  },
);
