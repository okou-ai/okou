// Reduction only. Remove each entry with its corresponding imported read.
export const platformReads = {
  "acquisition/events.ts": [
    "sendAcquisitionEvent$/signal | rootSignal$ | 7761aedc16026f9e",
  ],
  // The router subscription ends with either the page or the marker ref.
  "auth-v1-clerk.ts": [
    "createAuthV1ClerkSignals/attach$/routeSignal | pageSignal$ | 06b783d689ae86f2",
  ],
  "external/account-reads.ts": [
    "createAccountRead/prepare$/signal | rootSignal$ | 7761aedc16026f9e",
  ],
  "onboarding/onboarding-actions.ts": [
    "runOnboardingRequest$/sent | rootSignal$ | 78ddbeb49e4d1372",
    "sendOnboardingPrefillRequest$/sent | rootSignal$ | 072a9453a9a54cf1",
  ],
  "onboarding/onboarding-sources-first-catalog.ts": [
    "continueSourcesFirstIndustry$ | rootSignal$ | 4c1224db9df5288a",
  ],
  "onboarding/onboarding-sources-first-state.ts": [
    "restoreSourcesFirstDraft$ | rootSignal$ | 02c92c730c350f5e",
  ],
  // Page bootstrap falls back to root before the first route installs a page.
  "page-signal.ts": ["pageSignal$ | rootSignal$ | 7f51318036df1dbd"],
  "projects/project-action-shortcuts.ts": [
    "setupProjectActionShortcuts$/run | pageSignal$ | 9afa797cf4da3a49",
  ],
  "prompt-page/prompt-page-setup.ts": [
    "setupPromptPage$/rootSignal | rootSignal$ | d163f47a32384c5c",
  ],
  "queue-page/queue-plan-upgrade.ts": [
    "startQueuePlanUpgrade$ | pageSignal$ | eb9bf19fd38af6e0",
  ],
  "route.ts": [
    "publishWorkspaceLocation$ | rootSignal$ | f1d09104341806f7",
    "routeSessionChanged$ | rootSignal$ | 9efa809775f62b3e",
    "navigate$ | rootSignal$ | 92f3ba4cebe9d126",
    "detachedNavigateTo$ | rootSignal$ | 0f65b0fb217d60e8",
  ],
  "voice-io/voice-io-stt.ts": [
    "openAudioInputQuotaRecovery$ | pageSignal$ | 4d084b7361df0e27",
  ],
  "workflows-page/workflows-signals.ts": [
    "runWorkflowAutomationNow$/recencySignal | rootSignal$ | 91e817f49ab9a997",
  ],
};
