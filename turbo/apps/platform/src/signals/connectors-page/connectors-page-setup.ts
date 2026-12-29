import { searchParams$ } from "../route.ts";
import { setupAgentCatalog$ } from "../agent-catalog.ts";
import { thisMac$ } from "../desktop-computer.ts";
import { agentConnection$, standaloneAgent } from "../remote-agent.ts";
import { reloadComputerReleases$ } from "../computer-updates.ts";
import { standaloneTerminal, terminalConnection$ } from "../remote-terminal.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { ConnectorsPage } from "../../views/okou-page/connectors-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";
import { openLinkedCustomConnector$ } from "../okou-page/settings/custom-connectors.ts";

const showConnectors$ = command(({ get, set }, signal: AbortSignal) => {
  set(updatePage$, createElement(ConnectorsPage), "sidebar");
  const terminal = get(terminalConnection$);
  const agent = get(agentConnection$);
  if (terminal) {
    // Mac handles standalone links in its native viewer after confirmation.
    if (get(thisMac$) === undefined) {
      set(standaloneTerminal.open$, terminal, signal);
    }
  } else if (agent) {
    const ref = get(searchParams$).get("agentRef");
    if (ref) {
      let started = false;
      set(setupAgentCatalog$, signal, {
        host: agent,
        ref,
        open() {
          if (started || signal.aborted) {
            return;
          }
          started = true;
          set(standaloneAgent.reconnect$, agent, signal);
        },
      });
    } else {
      set(standaloneAgent.reconnect$, agent, signal);
    }
  }
});

export const setupConnectorsPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(subscribeBuiltinConnectorChanges$, signal);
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
    set(showConnectors$, signal);
    if (!get(agentConnection$) && !get(terminalConnection$)) {
      set(setupAgentCatalog$, signal);
    }
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.remoteDevices.title;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
