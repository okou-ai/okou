import { startConnectorDirectory$ } from "../connector-directory.ts";
import { startComputers$ } from "../owned-computers.ts";
import { startArtifactDirectory$ } from "../artifacts-page/owned-artifacts.ts";
import { command, computed, state } from "ccstate";
import { featureSwitchesContract } from "@okouai/api-contracts/client/feature-switches";
import type { LabFeatureSwitchItem } from "@okouai/api-contracts/contracts/feature-switches";
import type { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { clerk$ } from "../auth";
import { refreshChatListLayout$ } from "../chat-page/chat-list-layout.ts";
import { syncVisibleGitFolders$ } from "../projects/project-git.ts";
import { syncRoutePanel$ } from "../route.ts";
import {
  resetFeatureSwitches$,
  setFeatureSwitch$,
} from "../external/feature-switch.ts";

const labFeatureSwitchesReload$ = state(0);

/** Full Lab feature switch catalog, loaded only when the Lab page is open. */
export const labFeatureSwitches$ = computed(
  async (get): Promise<readonly LabFeatureSwitchItem[]> => {
    get(labFeatureSwitchesReload$);
    const createClient = get(apiClient$);
    const clerk = await get(clerk$);
    if (!clerk.user || !clerk.organization || !clerk.session) {
      return [];
    }

    const client = createClient(featureSwitchesContract, {
      apiBase: "api",
    });
    const result = await accept(client.lab(), [200]);
    return result.body.items;
  },
);

const reloadLabFeatureSwitches$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(labFeatureSwitchesReload$, (value) => {
      return value + 1;
    });
    await get(labFeatureSwitches$);
    signal.throwIfAborted();
  },
);

// Switches add sidebar entries and change the chat list's frame, so applying
// them can change the chat list's available height.

export const setLabFeatureSwitch$ = command(
  async (
    { set },
    overrides: Partial<Record<FeatureSwitchKey, boolean>>,
    root: AbortSignal,
    signal: AbortSignal,
  ) => {
    await set(setFeatureSwitch$, overrides, signal);
    signal.throwIfAborted();
    await Promise.all([
      set(startArtifactDirectory$, root),
      set(startConnectorDirectory$, root),
    ]);
    signal.throwIfAborted();
    await set(startComputers$, root);
    signal.throwIfAborted();
    await set(reloadLabFeatureSwitches$, signal);
    signal.throwIfAborted();
    await set(refreshChatListLayout$, signal);
    signal.throwIfAborted();
    set(syncRoutePanel$);
    set(syncVisibleGitFolders$);
  },
);

export const resetLabFeatureSwitches$ = command(
  async ({ set }, root: AbortSignal, signal: AbortSignal) => {
    await set(resetFeatureSwitches$, signal);
    signal.throwIfAborted();
    await Promise.all([
      set(startArtifactDirectory$, root),
      set(startConnectorDirectory$, root),
    ]);
    signal.throwIfAborted();
    await set(startComputers$, root);
    signal.throwIfAborted();
    await set(reloadLabFeatureSwitches$, signal);
    signal.throwIfAborted();
    await set(refreshChatListLayout$, signal);
    signal.throwIfAborted();
    set(syncRoutePanel$);
    set(syncVisibleGitFolders$);
  },
);
