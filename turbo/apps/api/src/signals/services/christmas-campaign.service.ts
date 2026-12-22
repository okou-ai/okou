import { command, computed } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  eligibleOffer,
  offerActive,
  type ChristmasOffer,
} from "./christmas-offer";
import { organizationAuthContext$ } from "../auth/auth-context";
import { createUserFeatureSwitchContext } from "./feature-switches.service";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);

export const christmasEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.Christmas2026, await get(features$));
});

export const eligibleOffer$ = command(
  async (
    { get, set },
    {
      category,
      credits,
    }: { category: ChristmasOffer["category"]; credits?: number },
    signal: AbortSignal,
  ) => {
    // Keep regular checkouts outside the campaign free of extra database reads.
    if (!offerActive(nowDate())) {
      return undefined;
    }
    const enabled = await get(christmasEnabled$);
    signal.throwIfAborted();
    if (!enabled) {
      return undefined;
    }
    const { userId, orgId } = get(organizationAuthContext$);
    return await eligibleOffer(set(writeDb$), userId, orgId, category, credits);
  },
);
