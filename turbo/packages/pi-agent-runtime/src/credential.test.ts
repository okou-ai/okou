import { describe, expect, it } from "vitest";
import { piModelConfigSchema } from "@okouai/api-contracts/contracts/runners";

import { materializePiAgentModelConfig } from "./credential";

describe("Pi agent credential resolution", () => {
  it("materializes generation 3 Auto priority in the API-key slot", async () => {
    const config = piModelConfigSchema.parse({
      schemaVersion: 3,
      dialect: "openai-responses",
      transport: "sse",
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "okou-1.0",
      serviceTier: "priority",
      credentialBindings: [
        {
          kind: "api-key",
          environment: "OPENAI_API_KEY",
          secretName: "OPENROUTER_API_KEY",
        },
      ],
    });
    const materialized = await materializePiAgentModelConfig({
      config,
      resolveCredential(binding) {
        expect(binding.secretName).toBe("OPENROUTER_API_KEY");
        return "opaque-key-placeholder";
      },
    });
    expect(materialized).toStrictEqual({
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "okou-1.0",
      serviceTier: "priority",
      dialect: "openai-responses",
      transport: "sse",
      apiKey: "opaque-key-placeholder",
    });
  });

  it("fails closed when the Auto credential is blank", async () => {
    const config = piModelConfigSchema.parse({
      schemaVersion: 5,
      dialect: "openai-completions",
      transport: "sse",
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "okou-1.0",
      credentialBindings: [
        {
          kind: "api-key",
          environment: "OPENAI_API_KEY",
          secretName: "OPENROUTER_API_KEY",
        },
      ],
    });
    await expect(
      materializePiAgentModelConfig({
        config,
        resolveCredential() {
          return " ";
        },
      }),
    ).rejects.toThrow("Pi api-key credential is unavailable");
  });

  it("materializes generation 2 as public Responses", async () => {
    const config = piModelConfigSchema.parse({
      schemaVersion: 2,
      dialect: "openai-responses",
      transport: "sse",
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "okou-1.0",
      credentialBindings: [
        {
          kind: "api-key",
          environment: "OPENAI_API_KEY",
          secretName: "OPENROUTER_API_KEY",
        },
      ],
    });

    await expect(
      materializePiAgentModelConfig({
        config,
        resolveCredential(binding) {
          expect(binding).toMatchObject({
            kind: "api-key",
            environment: "OPENAI_API_KEY",
            secretName: "OPENROUTER_API_KEY",
          });
          return "selected-key";
        },
      }),
    ).resolves.toStrictEqual({
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "okou-1.0",
      dialect: "openai-responses",
      apiKey: "selected-key",
      transport: "sse",
    });
  });
});
