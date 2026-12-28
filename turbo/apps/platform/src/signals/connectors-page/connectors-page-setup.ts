import { agentConnection$, standaloneAgent } from "../remote-agent.ts";
import { workspaceComputers$ } from "../external/feature-switch.ts";
import { reloadComputerReleases$ } from "../computer-updates.ts";
import { reloadQueueData$ } from "../queue-page/queue-signals.ts";
import { standaloneTerminal, terminalConnection$ } from "../remote-terminal.ts";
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

const showConnectors$ = command(({ get, set }, signal: AbortSignal) => {
  set(updatePage$, createElement(ConnectorsPage), "sidebar");
  const terminal = get(terminalConnection$);
  const agent = get(agentConnection$);
  if (terminal) {
    set(standaloneTerminal.open$, terminal, signal);
  } else if (agent) {
    set(standaloneAgent.reconnect$, agent, signal);
  }
});

export const setupConnectorsPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(subscribeBuiltinConnectorChanges$, signal);
    set(resetConnectorAccountDialogs$);
    const customInitialization = set(openLinkedCustomConnector$, signal);
    set(showConnectors$, signal);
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
    set(reloadComputerReleases$);
    const separate = get(workspaceComputers$);
    if (!separate) {
      set(reloadQueueData$);
    }
    set(showConnectors$, signal);
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return separate ? $.remoteDevices.title : $.computers.title;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
