import { parseTrustedPlatformLink } from "../chat-page/trusted-platform-url.ts";
import { computed } from "ccstate";

import { pathParams$, searchParams$ } from "../route.ts";
import {
  createSubscriptionResetSignals,
  parseSubscriptionResetUrl,
} from "../chat-page/subscription-reset-block.ts";

export const subscriptionResetPageSignals$ = computed((get) => {
  const id = String(get(pathParams$)?.subscriptionId ?? "");
  const query = get(searchParams$).toString();
  const link = parseTrustedPlatformLink(
    `/subscriptions/${encodeURIComponent(id)}/reset?${query}`,
  );
  const result = link && parseSubscriptionResetUrl(link);
  return result?.status === "valid"
    ? createSubscriptionResetSignals(result.descriptor)
    : null;
});
