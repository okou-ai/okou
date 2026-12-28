import { command, computed, state } from "ccstate";
import type { ComposerSignals } from "../okou-page/composer-signals.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { remoteDeviceDirectory$ } from "../remote-device-directory.ts";
import {
  openProjectEditor$,
  projectEditorFolderBrowser,
} from "../projects/project-ui.ts";
import { pathname$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

// Developer computer setup covers Mac/Linux clients only; count personal
// desktop and standalone devices even when they're offline.
export const onboardingComputer$ = computed(async (get) => {
  const devices = await get(remoteDeviceDirectory$);
  return devices.find((device) => {
    return (
      !device.sharedWithMe &&
      device.connections.some((connection) => {
        return connection.kind !== "android";
      })
    );
  });
});

// Hand off to the first Home visit only, without a URL flag or saved draft.
const pendingGuide$ = state<string | null>(null);
const activeGuide$ = state<string | null>(null);

export const queueDeveloperGuide$ = command(({ get, set }) => {
  set(pendingGuide$, get(authenticatedSessionKey$));
});

export const claimDeveloperGuide$ = command(({ get, set }) => {
  const session = get(pendingGuide$);
  set(pendingGuide$, null);
  const show = session !== null && session === get(authenticatedSessionKey$);
  set(activeGuide$, show ? session : null);
  return show;
});

export const developerGuideVisible$ = computed((get) => {
  const session = get(activeGuide$);
  return (
    session !== null &&
    session === get(authenticatedSessionKey$) &&
    get(pathname$) === ROUTES.home
  );
});

export const activateBuildAction$ = command(
  (
    { set },
    signals: ComposerSignals,
    action: "local_project" | "mention_computer" | "connect_device",
  ) => {
    set(signals.taskChips.home.cards.build.click$, action);
    if (action === "local_project") {
      set(openProjectEditor$);
      set(projectEditorFolderBrowser.setStep$, "devices");
    } else if (action === "mention_computer") {
      set(signals.editor.insertText$, "@");
    }
  },
);
