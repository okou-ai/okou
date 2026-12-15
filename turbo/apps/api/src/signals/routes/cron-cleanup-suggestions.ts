import { cronCleanupSuggestionsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { deliverPurchasedCreditExpiryReminders$ } from "../services/purchased-credit-expiry-feed.service";
import { cleanupSuggestions$ } from "../services/cron-cleanup-suggestions.service";
import { cronRoute } from "./cron-auth";

export const cronCleanupSuggestionsRoutes: readonly RouteEntry[] = [
  {
    route: cronCleanupSuggestionsContract.creditExpiry,
    handler: cronRoute(deliverPurchasedCreditExpiryReminders$),
  },
  {
    route: cronCleanupSuggestionsContract.cleanup,
    handler: cronRoute(cleanupSuggestions$),
  },
];
