import { createSingleDevicePresence } from "../computer-presence.ts";
import { standaloneDesktop, standaloneDesktopId$ } from "../remote-desktop.ts";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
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
import { syncComputersPagePresence$ } from "../okou-page/settings/connector-directory-route.ts";
import { openLinkedCustomConnector$ } from "../okou-page/settings/custom-connectors.ts";

const onStandalonePresence$ = command(
  ({ get, set }, deviceId: string, online: boolean | null) => {
    if (online !== true) {
      return;
    }
    if (
      get(terminalConnection$) === deviceId &&
      get(standaloneTerminal.terminalView$).phase === "disconnected"
    ) {
      set(standaloneTerminal.recover$);
    } else if (
      get(agentConnection$) === deviceId &&
      get(standaloneAgent.view$).phase === "disconnected"
    ) {
      set(standaloneAgent.recover$);
    } else if (get(standaloneDesktopId$) === deviceId) {
      const phase = get(standaloneDesktop.phase$);
      if (
        phase === "disconnected" ||
        phase === "offline" ||
        phase === "connectionFailed"
      ) {
        // Standalone desktop recovers in view-only watching mode, never control.
        set(standaloneDesktop.recover$);
      }
    }
  },
);

const standalonePresence = createSingleDevicePresence(onStandalonePresence$);

const showConnectors$ = command(({ get, set }, signal: AbortSignal) => {
  set(updatePage$, createElement(ConnectorsPage), "sidebar");
  const terminal = get(terminalConnection$);
  const agent = get(agentConnection$);
  const desktop = get(standaloneDesktopId$);
  // Mac handles standalone links in its native viewer after confirmation.
  if ((terminal || desktop) && get(thisMac$) !== undefined) {
    return;
  }
  const standaloneDeviceId = terminal ?? agent ?? desktop;
  if (standaloneDeviceId) {
    set(standalonePresence.watch$, standaloneDeviceId, signal);
  } else {
    set(syncComputersPagePresence$, signal);
  }
  if (terminal) {
    set(standaloneTerminal.open$, terminal, signal);
  } else if (agent) {
    set(standaloneAgent.open$, agent, signal);
  } else if (desktop) {
    set(standaloneDesktop.open$, desktop, signal);
  }
});

export const setupConnectorsPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(workspaceModeEnabled$)) {
      set(subscribeBuiltinConnectorChanges$, signal);
    }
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
  async ({ set }, signal: AbortSignal) => {
    set(reloadComputerReleases$);
    set(showConnectors$, signal);
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.remoteDevices.title;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
