import { command, computed, state } from "ccstate";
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

export const dismissDeveloperGuide$ = command(({ set }) => {
  set(activeGuide$, null);
});

export const startLocalProject$ = command(({ set }) => {
  set(openProjectEditor$);
  set(projectEditorFolderBrowser.setStep$, "devices");
});
