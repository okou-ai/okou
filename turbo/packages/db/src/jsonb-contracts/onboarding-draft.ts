import type { OnboardingDraftPayload } from "@okouai/api-contracts/validators/onboarding";

export type StoredOnboardingDraft = OnboardingDraftPayload;

export interface OnboardingSuggestionSource {
  readonly id: string;
  readonly slug: string;
  readonly revision: string;
}

export type StoredOnboardingSuggestionSources = OnboardingSuggestionSource[];
