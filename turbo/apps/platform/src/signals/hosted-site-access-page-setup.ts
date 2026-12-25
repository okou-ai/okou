import { command } from "ccstate";
import { createElement } from "react";
import { hostContract } from "@okouai/api-contracts/client/host";
import { hostedSiteAccessReasonSchema } from "@okouai/api-contracts/contracts/hosted-site-access";
import {
  hostedSiteAccessTitle,
  hostedSiteRecoveryCandidate,
  hostedSiteRecoveryTarget,
  hostedSiteSignInUrl,
} from "../lib/hosted-site-access.ts";
import { accept } from "../lib/accept.ts";
import { HostedSiteAccessPage } from "../views/hosted-site-authorization/hosted-site-access-page.tsx";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { updateDocumentTitle$ } from "./document-title.ts";
import { searchParams$ } from "./route.ts";
import { updatePage$ } from "./react-router.ts";
import { apiClient$ } from "./api-client.ts";
import { clerkUser$ } from "./auth.ts";

const resolveRecoveryTarget$ = command(
  async ({ get }, value: string | null, signal: AbortSignal) => {
    const platform = hostedSiteRecoveryTarget(value);
    if (platform) {
      return platform;
    }
    const candidate = hostedSiteRecoveryCandidate(value);
    if (!candidate) {
      return null;
    }
    const response = await accept(
      get(apiClient$)(hostContract).resolveCustomDomain({
        params: { hostname: candidate.hostname },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    return response.body ? candidate : null;
  },
);

export const setupHostedSiteAccessPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const target = await set(resolveRecoveryTarget$, params.get("url"), signal);
    const parsed = hostedSiteAccessReasonSchema.safeParse(params.get("reason"));
    const reason = parsed.success ? parsed.data : "denied";
    signal.throwIfAborted();
    // Only the verified site gets a fresh authorization request. A subsequent
    // denial builds a clean recovery URL, so it cannot restart itself.
    if (
      target &&
      parsed.success &&
      reason !== "unavailable" &&
      params.get("resume") === "1"
    ) {
      const user = await get(clerkUser$);
      signal.throwIfAborted();
      if (user) {
        location.replace(hostedSiteSignInUrl(target));
        return;
      }
    }
    set(updateDocumentTitle$, hostedSiteAccessTitle(reason));
    set(
      updatePage$,
      createElement(HostedSiteAccessPage, {
        target,
        reason,
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
