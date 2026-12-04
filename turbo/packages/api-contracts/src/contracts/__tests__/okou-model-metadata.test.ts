import { describe, expect, it } from "vitest";
import { OKOU_MODEL_METADATA, isOkouRunModel } from "../okou-model-metadata";

describe("Okou model metadata", () => {
  it("recognizes only own Okou model IDs", () => {
    expect(isOkouRunModel("okou-1.0")).toBeTruthy();
    expect(isOkouRunModel("okou-1-0")).toBeFalsy();
    expect(isOkouRunModel("toString")).toBeFalsy();
    expect(isOkouRunModel("__proto__")).toBeFalsy();
  });

  it.each([["okou-1.0", "gpt-6-luna", "@preset/okou-1-0", "max", 3]] as const)(
    "%s projects its backing model's OpenRouter limits into both runtimes, capping Pi at the Preset candidates' smallest window",
    (model, backingModel, presetModel, reasoningEffort, codexPriority) => {
      expect(OKOU_MODEL_METADATA[model]).toMatchObject({
        backingModel,
        openRouterModelId: `openai/${backingModel}`,
        presetModel,
        reasoningEffort,
        pi: {
          contextWindow: 1_000_000,
          maxTokens: 128_000,
        },
        codex: {
          contextWindow: 1_050_000,
          maxContextWindow: 1_050_000,
          effectiveContextWindowPercent: 87,
          priority: codexPriority,
        },
      });
    },
  );
});
