/**
 * Feature Switches API Handlers
 *
 * Mock handlers for /api/feature-switches endpoint.
 *
 */

import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { mockApi } from "../msw-contract.ts";

let currentMockFeatureSwitches: Record<string, boolean> = {};

export function resetMockFeatureSwitches(): void {
  currentMockFeatureSwitches = {};
}

export function setCurrentMockFeatureSwitches(
  switches: Record<string, boolean>,
): void {
  currentMockFeatureSwitches = { ...switches };
}

export function getCurrentMockFeatureSwitches(): Readonly<
  Record<string, boolean>
> {
  return currentMockFeatureSwitches;
}

export const apiFeatureSwitchesHandlers = [
  mockApi(featureSwitchesContract.get, ({ respond }) => {
    return respond(200, {
      switches: { ...currentMockFeatureSwitches },
      effectiveSwitches: { ...currentMockFeatureSwitches },
    });
  }),

  mockApi(featureSwitchesContract.update, ({ body, respond }) => {
    currentMockFeatureSwitches = {
      ...currentMockFeatureSwitches,
      ...body.switches,
    };
    return respond(200, {
      switches: { ...currentMockFeatureSwitches },
      effectiveSwitches: { ...currentMockFeatureSwitches },
    });
  }),

  mockApi(featureSwitchesContract.delete, ({ respond }) => {
    currentMockFeatureSwitches = {};
    return respond(200, { deleted: true as const });
  }),
];
