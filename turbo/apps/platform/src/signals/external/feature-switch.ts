import { command, computed, state } from "ccstate";
import { featureSwitchesContract } from "@okouai/api-contracts/client/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { clerk$ } from "../auth";
import { apiClient$ } from "../api-client.ts";
import { setWorkflowAsSkills } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { invalidateUserModels$ } from "./user-models.ts";

function buildFeatureStates(
  enabled: readonly string[],
): Record<FeatureSwitchKey, boolean> {
  const enabledSet = new Set(enabled);
  const states = {} as Record<FeatureSwitchKey, boolean>;
  for (const key of Object.values(FeatureSwitchKey)) {
    states[key] = enabledSet.has(key);
  }
  return states;
}

const EMPTY_FEATURE_SWITCHES: Record<FeatureSwitchKey, boolean> = Object.freeze(
  buildFeatureStates([]),
);

const internalReloadFeatureSwitches$ = state(0);

/** The server-evaluated feature switches for the active workspace. */
export const featureSwitches$ = computed(async (get) => {
  get(internalReloadFeatureSwitches$);
  const createClient = get(apiClient$);
  const clerk = await get(clerk$);
  if (!clerk.user || !clerk.organization || !clerk.session) {
    return EMPTY_FEATURE_SWITCHES;
  }

  const client = createClient(featureSwitchesContract, {
    apiBase: "api",
  });
  const result = await accept(client.enabled(), [200]);
  return buildFeatureStates(result.body.enabled);
});

// Links need a synchronous href before a click, including for open-in-new-tab.
// Bootstrap and Lab updates both wait for the server's evaluated switches.
const loadedFeatureSwitches$ = state(EMPTY_FEATURE_SWITCHES);
export const workflowAsSkills$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.WorkflowAsSkills];
});
export const terminalColorThemes$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.TerminalColorThemes];
});
export const runEstimateEnabled$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.RunEstimate];
});
export const composerVoiceOnly$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.ComposerVoiceOnly];
});
export const composerRoundControls$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.ComposerRoundControls];
});
export const chatExternalLinkCopy$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.ChatExternalLinkCopy];
});
// Pick the transcript layout on the first render, including loading skeletons.
export const chatReplyLayout$ = computed((get) => {
  const switches = get(loadedFeatureSwitches$);
  const nameLine = switches[FeatureSwitchKey.ChatReplyNameLine];
  const hideAvatar = switches[FeatureSwitchKey.HideChatReplyAvatar];
  return { nameLine, hideAvatar, avatarColumn: !nameLine && !hideAvatar };
});
export const mailReviewRecovery$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.GoogleOAuthRemediation];
});
export const smoothMailDraftExpansion$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.SmoothMailDraftExpansion];
});
export const threadRecentsEnabled$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.ThreadRecents];
});
export const keepPanelOnNavigation$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.KeepPanelOnNavigation];
});
export const workspaceSidebarEnabled$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.WorkspaceSidebar];
});
export const workspacePanelToggleEnabled$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.WorkspacePanelToggle];
});
export const imagePreviewModeEnabled$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.ImagePreviewMode];
});
export const artifactOpenInGoogleDrive$ = computed((get) => {
  return get(loadedFeatureSwitches$)[
    FeatureSwitchKey.ArtifactOpenInGoogleDrive
  ];
});
export const presentationColorThemes$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.PresentationColorThemes];
});
export const unifiedBuildHome$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.UnifiedBuildHome];
});
export const localCodingAgentsEnabled$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.LocalCodingAgents];
});
export const composerImageCategories$ = computed((get) => {
  return get(loadedFeatureSwitches$)[FeatureSwitchKey.ComposerImageCategories];
});
export const loadFeatureSwitches$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const pending = get(featureSwitches$);
    const switches = await pending;
    signal.throwIfAborted();
    if (pending === get(featureSwitches$)) {
      set(loadedFeatureSwitches$, switches);
      setWorkflowAsSkills(switches[FeatureSwitchKey.WorkflowAsSkills]);
    }
  },
);

const reloadFeatureSwitch$ = command(async ({ set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  set(internalReloadFeatureSwitches$, (value) => {
    return value + 1;
  });
  await set(loadFeatureSwitches$, signal);
});

export const setFeatureSwitch$ = command(
  async (
    { get, set },
    overrides: Partial<Record<FeatureSwitchKey, boolean>>,
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(featureSwitchesContract, {
      apiBase: "api",
    });
    signal.throwIfAborted();
    await accept(
      client.update({
        body: { switches: overrides },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    await set(reloadFeatureSwitch$, signal);
    set(invalidateUserModels$);
  },
);

export const resetFeatureSwitches$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const client = get(apiClient$)(featureSwitchesContract, {
      apiBase: "api",
    });
    signal.throwIfAborted();
    await accept(client.delete({ fetchOptions: { signal } }), [200]);
    signal.throwIfAborted();
    await set(reloadFeatureSwitch$, signal);
    set(invalidateUserModels$);
  },
);
