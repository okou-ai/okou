import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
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
  plugins: [
    {
      name: "builtin-template-copy",
      onEnd(keys) {
        // Expand the two object selectors into the actual API catalog at
        // extraction time. A new slug then needs copy in every locale.
        const catalog = buildBuiltinTemplatesResponse();
        function add(key: string, defaultValue: string) {
          keys.set(`common:${key}`, { ns: "common", key, defaultValue });
        }
        if (keys.delete("common:chat.templates.builtinTitles")) {
          for (const item of [
            ...catalog.presentations,
            ...catalog.documents,
            ...catalog.illustrations,
            ...catalog.posters,
            ...catalog.technicalImages,
            ...catalog.productMaterialImages,
          ]) {
            add(
              `chat.templates.builtinTitles.${item.slug}`,
              item.title.replace(/^Ambient /u, ""),
            );
          }
        }
        if (keys.delete("common:documentTemplates.descriptions")) {
          for (const item of catalog.documents) {
            add(
              `documentTemplates.descriptions.${item.slug}`,
              item.description,
            );
          }
        }
      },
    },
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
      // These translated overrides are selected as a bundle after Lab loads.
      "workflowAsSkills.*",
      // Codex status and activity labels are selected from live diagnostics.
      "agentContext.subagents.*",
      // These labels are selected by normalized file kind and recovery reason.
      "artifacts.kinds.*",
      "chat.errors.recovery.*",
      // Brand guide captions are selected by the stable catalog slug.
      "chat.templates.brandGuides.*",
      // Local galleries select their labels by card ID or design slug.
      "chat.templates.cardTitles.*",
      "chat.templates.showcaseTitles.*",
      "chat.templates.socialTitles.*",
      // Desktop connection status is selected by the active phase.
      "remoteDesktop.*",
      // The network diagram localizes region codes supplied by the API.
      "remoteDevices.usage.relayRegions.*",
      // Bounce notices select the contract-defined delivery failure at runtime.
      "chat.mail.bounceReason.*",
      // Document purposes are selected from the shared catalog at runtime.
      "documentTemplates.categories.*",
      // The setup wizard selects a step at runtime.
      "connectors.providerSettings.feishuLark.steps.*",
      // The connect pages select their provider at runtime.
      "connectors.providerConnect.feishu.*",
      "connectors.providerConnect.lark.*",
      // Developer setup selects instructions by MCP client and examples by app.
      "onboarding.developer.clients.*",
      "onboarding.developer.instructions.*",
      "onboarding.developer.agentHints.*",
      "onboarding.developer.cloud.*",
      "onboarding.developer.tasks.*",
      "onboarding.developer.access.*",
      "onboarding.developer.prompt.*",
      "onboarding.developer.computer.*",
      "onboarding.developer.session.*",
      // The task switcher uses one sample ID for the label, prompt and response.
      "onboarding.developer.labels.*",
      "onboarding.developer.questions.*",
      "onboarding.developer.answers.*",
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
