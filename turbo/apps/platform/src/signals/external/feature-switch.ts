import { command, computed, state } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { clerk$ } from "../auth";
import { featureSwitchClient$, setCloudflareApi$ } from "../api-client.ts";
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
  const client = get(featureSwitchClient$);
  const clerk = await get(clerk$);
  if (!clerk.user || !clerk.organization || !clerk.session) {
    return EMPTY_FEATURE_SWITCHES;
  }

  const result = await accept(client.enabled(), [200]);
  return buildFeatureStates(result.body.enabled);
});

// Install only the last server-confirmed decision. Regular API calls never
// have to wait for a switch lookup or make one of their own.
export const applyFeatureSwitches$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const pending = get(featureSwitches$);
    const features = await pending;
    signal.throwIfAborted();
    if (get(featureSwitches$) === pending) {
      set(setCloudflareApi$, features[FeatureSwitchKey.CloudflareApi]);
    }
  },
);

const reloadFeatureSwitch$ = command(async ({ set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  set(internalReloadFeatureSwitches$, (value) => {
    return value + 1;
  });
  await set(applyFeatureSwitches$, signal);
  signal.throwIfAborted();
});

export const setFeatureSwitch$ = command(
  async (
    { get, set },
    overrides: Partial<Record<FeatureSwitchKey, boolean>>,
    signal: AbortSignal,
  ) => {
    const client = get(featureSwitchClient$);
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
    const client = get(featureSwitchClient$);
    signal.throwIfAborted();
    await accept(client.delete({ fetchOptions: { signal } }), [200]);
    signal.throwIfAborted();
    await set(reloadFeatureSwitch$, signal);
    set(invalidateUserModels$);
  },
);
