import { command, computed, state } from "ccstate";
import type { ComposerSignals } from "../okou-page/composer-signals.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { remoteDeviceDirectory$ } from "../remote-device-directory.ts";
import {
  openProjectEditor$,
  projectEditorFolderBrowser,
} from "../projects/project-ui.ts";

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

// Open the mobile composer once after developer onboarding.
const pendingComposeSession$ = state<string | null>(null);

export const queueDeveloperCompose$ = command(({ get, set }) => {
  set(pendingComposeSession$, get(authenticatedSessionKey$));
});

export const claimDeveloperCompose$ = command(({ get, set }) => {
  const session = get(pendingComposeSession$);
  set(pendingComposeSession$, null);
  return session !== null && session === get(authenticatedSessionKey$);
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
