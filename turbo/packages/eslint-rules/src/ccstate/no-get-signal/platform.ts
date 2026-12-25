// Reduction only. Remove each entry with its corresponding imported read.
export const platformReads = {
  "acquisition/events.ts": [
    "sendAcquisitionEvent$/signal | rootSignal$ | 7761aedc16026f9e",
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
  "projects/project-action-shortcuts.ts": [
    "setupProjectActionShortcuts$/run | pageSignal$ | 9afa797cf4da3a49",
  ],
  "prompt-page/prompt-page-setup.ts": [
    "setupPromptPage$/rootSignal | rootSignal$ | d163f47a32384c5c",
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
};
