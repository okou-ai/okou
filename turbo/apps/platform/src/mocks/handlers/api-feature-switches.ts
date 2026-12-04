/**
 * Feature Switches API Handlers
 *
 * Mock handlers for /api/feature-switches endpoints.
 *
 */

import {
  featureSwitchesContract,
  type LabFeatureSwitchItem,
} from "@okouai/api-contracts/contracts/feature-switches";
import {
  getAllFeatureStates,
  getFeatureSwitchMetadata,
  isFeatureSwitchAvailable,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mockedClerk } from "../../__tests__/mock-auth.ts";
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

export function evaluateMockFeatureStates(
  overrides: Partial<Record<FeatureSwitchKey, boolean>> = {},
): Record<FeatureSwitchKey, boolean> {
  return getAllFeatureStates({
    userId: mockedClerk.user?.id,
    orgId: mockedClerk.organization?.id,
    overrides,
  });
}

export function enabledKeysFromStates(
  states: Record<FeatureSwitchKey, boolean>,
): string[] {
  return Object.values(FeatureSwitchKey).filter((key) => {
    return states[key];
  });
}

export function buildMockLabItems(
  overrides: Partial<Record<FeatureSwitchKey, boolean>> = {},
): LabFeatureSwitchItem[] {
  const ctx = {
    userId: mockedClerk.user?.id,
    orgId: mockedClerk.organization?.id,
  };
  const states = evaluateMockFeatureStates(overrides);
  const metadata = getFeatureSwitchMetadata();
  return Object.values(FeatureSwitchKey)
    .filter((key) => {
      return isFeatureSwitchAvailable(key, ctx);
    })
    .sort((a, b) => {
      return a.localeCompare(b, undefined, { sensitivity: "base" });
    })
    .map((key) => {
      const entry = metadata[key];
      return {
        key,
        enabled: states[key],
        maintainer: entry.maintainer,
        description: entry.description,
        rolloutStage: entry.rolloutStage,
      };
    });
}

export const apiFeatureSwitchesHandlers = [
  mockApi(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: enabledKeysFromStates(evaluateMockFeatureStates()),
    });
  }),

  mockApi(featureSwitchesContract.lab, ({ respond }) => {
    return respond(200, {
      items: buildMockLabItems(),
    });
  }),

  mockApi(featureSwitchesContract.get, ({ respond }) => {
    return respond(200, {
      switches: { ...currentMockFeatureSwitches },
      effectiveSwitches: evaluateMockFeatureStates(
        currentMockFeatureSwitches as Partial<
          Record<FeatureSwitchKey, boolean>
        >,
      ),
    });
  }),

  mockApi(featureSwitchesContract.update, ({ body, respond }) => {
    currentMockFeatureSwitches = {
      ...currentMockFeatureSwitches,
      ...body.switches,
    };
    return respond(200, {
      switches: { ...currentMockFeatureSwitches },
      effectiveSwitches: evaluateMockFeatureStates(
        currentMockFeatureSwitches as Partial<
          Record<FeatureSwitchKey, boolean>
        >,
      ),
    });
  }),

  mockApi(featureSwitchesContract.delete, ({ respond }) => {
    currentMockFeatureSwitches = {};
    return respond(200, { deleted: true as const });
  }),
];
