import { computed, type Computed } from "ccstate";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { RunPrompt } from "../run-prompt-and-skills";

export const PHONE_USE_INSTRUCTION =
  "iPhone: okou phone-use --help first. Owner handles authentication. Observe before actions, verify afterward. Stop on lost authority.";

export function createPhoneUsePrompt(
  features$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const features = await get(features$);
    const enabled = isFeatureEnabled(FeatureSwitchKey.PhoneUse, features);
    return {
      systemPromptVariables: {
        phoneUseContext: enabled ? PHONE_USE_INSTRUCTION : "",
      },
      userPromptVariables: {},
    };
  });
}
