import { reloadQueueData$ } from "../queue-page/queue-signals.ts";
import { computersEnabled$ } from "../computers.ts";
import { NotFoundPage } from "../../views/not-found-page.tsx";
import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { ConnectorsPage } from "../../views/okou-page/connectors-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { resetConnectorAccountDialogs$ } from "../okou-page/settings/connector-account-dialogs.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";
import { openLinkedCustomConnector$ } from "../okou-page/settings/custom-connectors.ts";

export const setupConnectorsPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(subscribeBuiltinConnectorChanges$, signal);
    set(resetConnectorAccountDialogs$);
    const customInitialization = set(openLinkedCustomConnector$, signal);
    set(updatePage$, createElement(ConnectorsPage), "sidebar");
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.connectors.catalog.title;
      }),
    );
    await customInitialization;
    signal.throwIfAborted();
    await set(hideAppSkeleton$, signal);
  },
);

export const setupComputersPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const enabled = await get(computersEnabled$);
    signal.throwIfAborted();
    if (enabled) {
      set(reloadQueueData$);
      set(updatePage$, createElement(ConnectorsPage), "sidebar");
      set(
        updateDocumentTitle$,
        i18n.t(($) => {
          return $.computers.title;
        }),
      );
    } else {
      set(updatePage$, createElement(NotFoundPage), "sidebar");
    }
    await set(hideAppSkeleton$, signal);
  },
);
