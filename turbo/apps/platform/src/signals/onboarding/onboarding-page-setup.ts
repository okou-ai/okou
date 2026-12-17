import { loadMarketingHandoff$ } from "../prompt-page/marketing-handoff.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { OnboardingSourcesFirstPromptPage } from "../../views/onboarding-sources-first/onboarding-prompt-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { brandName$ } from "../branding.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";
import { updatePage$ } from "../react-router.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import {
  continueToPromptOrHome$,
  sendOnboardingPrefillRequest$,
} from "./onboarding-actions.ts";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { trySkipOnboarding$ } from "./onboarding-entry.ts";
import { claimSourcesFirstStartEvent$ } from "./onboarding-sources-first-state.ts";
import {
  clearOnboardingPasteState$,
  hydrateOnboardingRoute$,
} from "./onboarding-state.ts";
import { capturePaidOnboardingStepViewed$ } from "../bootstrap/paid-funnel-telemetry.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { sendAcquisitionEvent$ } from "../acquisition/events.ts";
import { loadOnboardingPrefill$ } from "./onboarding-prefill.ts";

/** Both content transports render the original prompt step. */
const showOnboardingPromptPage$ = command(
  async (
    { get, set },
    params: URLSearchParams,
    manifest: Pick<PrefillManifest, "prompt" | "files"> | undefined,
    signal: AbortSignal,
  ): Promise<void> => {
    set(subscribeBuiltinConnectorChanges$, signal);
    if (set(claimSourcesFirstStartEvent$)) {
      set(sendAcquisitionEvent$, "onboarding-start");
    }
    set(hydrateOnboardingRoute$, params, manifest);
    signal.addEventListener(
      "abort",
      () => {
        // Release retained upload Files without blanking the still-visible draft.
        set(clearOnboardingPasteState$);
      },
      { once: true },
    );
    const title = i18n.t(
      ($) => {
        return $.onboarding.documentTitles.make;
      },
      { brandName: get(brandName$) },
    );
    set(updatePage$, createElement(OnboardingSourcesFirstPromptPage), "none");
    set(updateDocumentTitle$, title);
    await set(hideAppSkeleton$, signal);
    set(capturePaidOnboardingStepViewed$);
  },
);

/** UUID entry follows the same new-member review / existing-member send journey. */
export const setupOnboardingPrefillPage$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const prefill = await set(loadOnboardingPrefill$, signal);
    if (!prefill?.manifest) {
      return;
    }
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (!status.needsOnboarding) {
      await set(sendOnboardingPrefillRequest$, prefill.manifest, signal);
      return;
    }
    await set(
      showOnboardingPromptPage$,
      new URLSearchParams(),
      prefill.manifest,
      signal,
    );
  },
);

/** Legacy prompt and hash links retain their existing entry behavior. */
export const setupOnboardingPromptPage$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const params = get(searchParams$);
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (!status.needsOnboarding) {
      set(continueToPromptOrHome$, params);
      return;
    }
    if (await set(trySkipOnboarding$, signal)) {
      return;
    }
    if (!status.isAdmin && !params.get("handoff")) {
      set(continueToPromptOrHome$, params);
      return;
    }
    const handoff = await set(loadMarketingHandoff$, signal);
    signal.throwIfAborted();
    if (params.get("handoff") && !handoff) {
      set(detachedNavigateTo$, ROUTES.onboarding, {
        searchParams: get(searchParams$),
        replace: true,
      });
      return;
    }
    await set(showOnboardingPromptPage$, params, handoff?.manifest, signal);
  },
);
