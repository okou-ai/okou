import { defineConfig } from "i18next-cli";

export default defineConfig({
  locales: [
    "en-US",
    "pt-BR",
    "ja-JP",
    "ko-KR",
    "id-ID",
    "de-DE",
    "es-ES",
    "it-IT",
    "fr-FR",
    "hi-IN",
    "zh-Hans",
    "zh-Hant",
  ],
  extract: {
    input: ["src/**/*.{ts,tsx}"],
    ignore: [
      "src/**/__tests__/**",
      "src/**/*.test.{ts,tsx}",
      "src/**/*.spec.{ts,tsx}",
      "src/mocks/**",
      "src/test/**",
    ],
    output: "src/i18n/locales/{{language}}/{{namespace}}.json",
    defaultNS: "common",
    functions: ["i18n.t"],
    preservePatterns: [
      // Desktop connection status is selected by the active phase.
      "remoteDesktop.*",
      // Host review cards select effects, states and blockers at runtime.
      "hostAuthorization.effect.*",
      "hostAuthorization.status.*",
      "hostAuthorization.blocked.*",
      // VNC settings select one allow-listed connection failure at runtime.
      "vnc.connectionStatus.reasons.*",
      // Bounce notices select the contract-defined delivery failure at runtime.
      "chat.mail.bounceReason.*",
      "activity.network.details.*",
      // Document purposes are selected from the shared catalog at runtime.
      "documentTemplates.categories.*",
      // The setup wizard selects a step at runtime.
      "connectors.providerSettings.feishuLark.steps.*",
      // The connect pages select their provider at runtime.
      "connectors.providerConnect.feishu.*",
      "connectors.providerConnect.lark.*",
      // Source-first onboarding indexes these by industry, source family, or
      // connector slug at runtime.
      "onboarding.sourcesFirst.capabilities.items.*",
      "onboarding.sourcesFirst.industries.*",
      "onboarding.sourcesFirst.startingPrompt.*",
      "onboarding.sourcesFirst.outcomes.*",
      "onboarding.sourcesFirst.outputFormats.*",
      // Paid tool rows select copy by the shared tool catalog at runtime.
      "settings.paidTools.tools.*",
      // Billing surveys label each contract-defined answer at runtime.
      "billing.survey.creditsExhausted.answers.*",
      "billing.survey.checkoutAbandoned.answers.*",
    ],
    primaryLanguage: "en-US",
    useTranslationNames: ["useTranslation"],
  },
});
