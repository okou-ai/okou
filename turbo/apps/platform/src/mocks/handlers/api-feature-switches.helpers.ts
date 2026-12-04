/**
 * Test-side override helper for the /api/feature-switches GET handlers.
 *
 * Kept separate from `api-feature-switches.ts` so the default handler module
 * remains stateless and test-specific overrides stay in test code.
 */

import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import type { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { mockApi } from "../msw-contract.ts";
import { server } from "../server.ts";
import {
  buildMockLabItems,
  enabledKeysFromStates,
  evaluateMockFeatureStates,
  setCurrentMockFeatureSwitches,
} from "./api-feature-switches.ts";

export function setMockFeatureSwitches(
  switches: Partial<Record<string, boolean>>,
): void {
  const sanitized: Record<string, boolean> = {};
  for (const [key, value] of Object.entries(switches)) {
    if (value !== undefined) {
      sanitized[key] = value;
    }
  }
  setCurrentMockFeatureSwitches(sanitized);
  const typedOverrides = sanitized as Partial<
    Record<FeatureSwitchKey, boolean>
  >;
  server.use(
    mockApi(featureSwitchesContract.enabled, ({ respond }) => {
      return respond(200, {
        enabled: enabledKeysFromStates(
          evaluateMockFeatureStates(typedOverrides),
        ),
      });
    }),
    mockApi(featureSwitchesContract.lab, ({ respond }) => {
      return respond(200, {
        items: buildMockLabItems(typedOverrides),
      });
    }),
    mockApi(featureSwitchesContract.get, ({ respond }) => {
      return respond(200, {
        switches: sanitized,
        effectiveSwitches: evaluateMockFeatureStates(typedOverrides),
      });
    }),
  );
}
