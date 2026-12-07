import { once } from "node:events";
import { createServer, type IncomingHttpHeaders } from "node:http";
import { zstdDecompressSync } from "node:zlib";
import { describe, expect, it, vi } from "vitest";

import { normalizeContext } from "@earendil-works/pi-ai";
import { piModelConfigSchema } from "@okouai/api-contracts/contracts/runners";
import { materializePiAgentModelConfig } from "./credential";

import { piAgentStreamForConfig } from "./model";
import { resolvePiAgentModel } from "./model-catalog";

const OKOU_AUTO = {
  provider: "openrouter",
  baseUrl: "https://openrouter.ai/api/v1",
  apiKey: "test-key",
  model: "@preset/okou-1-0",
  catalogModel: "okou-1.0",
  dialect: "openai-responses",
  transport: "sse",
} as const;

async function retryableProvider() {
  const requests: Array<{
    url: string | undefined;
    headers: IncomingHttpHeaders;
    body: unknown;
  }> = [];
  const server = createServer((request, response) => {
    void (async () => {
      const chunks: Buffer[] = [];
      for await (const chunk of request) {
        chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk));
      }
      const bytes = Buffer.concat(chunks);
      requests.push({
        url: request.url,
        headers: request.headers,
        body: JSON.parse(
          (request.headers["content-encoding"] === "zstd"
            ? zstdDecompressSync(bytes)
            : bytes
          ).toString("utf8"),
        ) as unknown,
      });
      response.writeHead(429, { "content-type": "application/json" });
      response.end(JSON.stringify({ error: { message: "stop" } }));
    })().catch((error: unknown) => {
      response.destroy(
        error instanceof Error ? error : new Error(String(error)),
      );
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const address = server.address();
  if (!address || typeof address === "string") {
    throw new Error("Expected a TCP provider address");
  }
  return {
    baseUrl: `http://127.0.0.1:${address.port}`,
    requests,
    close() {
      return new Promise<void>((resolve, reject) => {
        server.close((error) => {
          if (error) reject(error);
          else resolve();
        });
      });
    },
  };
}

describe("Pi agent model adapter", () => {
  it.each([
    { catalogModel: "okou-1.0", runtimeModel: "@preset/okou-1-0" },
    { catalogModel: "auto", runtimeModel: "@preset/okou-experimental" },
    { catalogModel: undefined, runtimeModel: "@preset/okou-1-0-dsf" },
  ])(
    "sends captured $catalogModel / $runtimeModel to Responses with its bound credential",
    async ({ catalogModel, runtimeModel }) => {
      const provider = await retryableProvider();
      try {
        const config = await materializePiAgentModelConfig({
          config: {
            provider: "openrouter",
            baseUrl: provider.baseUrl,
            model: runtimeModel,
            ...(catalogModel === undefined ? {} : { catalogModel }),
            schemaVersion: 2,
            dialect: "openai-responses",
            transport: "sse",
            credentialBindings: [
              {
                kind: "api-key",
                environment: "OPENAI_API_KEY",
                secretName: "OPENROUTER_API_KEY",
              },
            ],
          },
          resolveCredential: () => {
            return "selected-public-key";
          },
        });
        const model = resolvePiAgentModel(config);
        if (!model) throw new Error("Expected a public model");
        const result = await piAgentStreamForConfig(config)(
          model,
          normalizeContext({
            messages: [{ role: "user", content: "hello", timestamp: 1 }],
          }),
          { apiKey: config.apiKey },
        ).result();
        expect(result.stopReason).toBe("error");
        expect(provider.requests).toHaveLength(1);
        expect(provider.requests[0]).toMatchObject({
          url: "/responses",
          headers: { authorization: "Bearer selected-public-key" },
          body: { model: runtimeModel, stream: true, store: false },
        });
        expect(provider.requests[0]?.headers).not.toHaveProperty(
          "chatgpt-account-id",
        );
      } finally {
        await provider.close();
      }
    },
  );

  it.each([
    {
      name: "OpenRouter DeepSeek Flash",
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "deepseek/deepseek-v4-flash",
    },
    {
      name: "OpenRouter DeepSeek Pro",
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "deepseek/deepseek-v4-pro",
    },
    {
      name: "OpenRouter Luna",
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "openai/gpt-6-luna",
    },
  ])(
    "projects $name catalog metadata onto Responses without Chat fields",
    async ({ name: _name, ...config }) => {
      const materialized = await materializePiAgentModelConfig({
        config: piModelConfigSchema.parse({
          ...config,
          schemaVersion: 2,
          dialect: "openai-responses",
          transport: "sse",
          credentialBindings: [
            {
              kind: "api-key",
              environment: "OPENAI_API_KEY",
              secretName: "OPENROUTER_API_KEY",
            },
          ],
        }),
        resolveCredential: () => {
          return "test-key";
        },
      });
      const model = resolvePiAgentModel(materialized);

      expect(model).toMatchObject({
        id: config.model,
        provider: config.provider,
        baseUrl: config.baseUrl,
        api: "openai-responses",
      });
      expect(model).not.toHaveProperty("compat");
      expect(model).not.toHaveProperty("samplingParams");
    },
  );

  it("leaves Okou reasoning entirely to the OpenRouter Preset", async () => {
    const provider = await retryableProvider();
    try {
      const config = {
        provider: "openrouter",
        baseUrl: provider.baseUrl,
        apiKey: "okou-preset-key",
        model: "@preset/okou-1-0",
        catalogModel: "okou-1.0",
        dialect: "openai-responses",
        transport: "sse",
      } as const;
      const model = resolvePiAgentModel(config);
      if (!model) throw new Error("Expected an Okou model");

      await piAgentStreamForConfig(config)(
        model,
        normalizeContext({
          messages: [{ role: "user", content: "hello", timestamp: 1 }],
        }),
        { apiKey: config.apiKey },
      ).result();

      expect(provider.requests).toHaveLength(1);
      expect(provider.requests[0]?.body).toMatchObject({
        model: "@preset/okou-1-0",
        stream: true,
        store: false,
      });
      expect(provider.requests[0]?.body).not.toHaveProperty("reasoning");
    } finally {
      await provider.close();
    }
  });

  it.each([
    { catalogModel: "okou-1.0", runtimeModel: "@preset/okou-1-0" },
    { catalogModel: "auto", runtimeModel: "@preset/okou-experimental" },
    { catalogModel: undefined, runtimeModel: "@preset/okou-1-0-dsf" },
  ])(
    "sends captured $catalogModel / $runtimeModel to Gen5 Chat Completions with Preset-owned policy",
    async ({ catalogModel, runtimeModel }) => {
      const provider = await retryableProvider();
      try {
        const materialized = await materializePiAgentModelConfig({
          config: {
            schemaVersion: 5,
            dialect: "openai-completions",
            transport: "sse",
            provider: "openrouter",
            baseUrl: provider.baseUrl,
            model: runtimeModel,
            ...(catalogModel === undefined ? {} : { catalogModel }),
            credentialBindings: [
              {
                kind: "api-key",
                environment: "OPENAI_API_KEY",
                secretName: "OPENROUTER_API_KEY",
              },
            ],
          },
          resolveCredential: () => {
            return "selected-public-key";
          },
        });
        const config = { ...materialized, sessionAffinityKey: "thread-1" };
        const model = resolvePiAgentModel(config);
        if (!model) throw new Error("Expected an Okou model");
        expect(model).toMatchObject({
          api: "openai-completions",
          reasoning: false,
          contextWindow: 1_000_000,
          compat: {
            thinkingFormat: "openrouter",
            cacheControlFormat: "anthropic",
            sendSessionAffinityHeaders: true,
            sessionAffinityFormat: "openrouter",
          },
        });

        await piAgentStreamForConfig(config)(
          model,
          normalizeContext({
            systemPrompt: "You are Okou.",
            messages: [{ role: "user", content: "hello", timestamp: 1 }],
          }),
          {
            apiKey: config.apiKey,
            sessionId: "pi-session",
          },
        ).result();

        expect(provider.requests.length).toBeGreaterThan(0);
        const request = provider.requests[0];
        expect(request).toMatchObject({
          url: "/chat/completions",
          headers: {
            authorization: "Bearer selected-public-key",
            "x-session-id": "thread-1",
          },
          body: {
            model: runtimeModel,
            stream: true,
            messages: [
              {
                role: "system",
                content: [
                  {
                    type: "text",
                    text: "You are Okou.",
                    cache_control: { type: "ephemeral" },
                  },
                ],
              },
              {
                role: "user",
                content: [
                  {
                    type: "text",
                    text: "hello",
                    cache_control: { type: "ephemeral" },
                  },
                ],
              },
            ],
          },
        });
        expect(request?.body).not.toHaveProperty("reasoning");
        expect(request?.body).not.toHaveProperty("reasoning_effort");
        expect(request?.body).not.toHaveProperty("input");
      } finally {
        await provider.close();
      }
    },
  );

  it.each([["okou-1.0", "@preset/okou-1-0", "Auto", 0.2, 1.2]] as const)(
    "resolves independent %s metadata for request preset %s",
    (catalogModel, model, name, input, output) => {
      expect(
        resolvePiAgentModel({
          provider: "openrouter",
          baseUrl: "https://openrouter.ai/api/v1",
          apiKey: "test-key",
          model,
          catalogModel,
          dialect: "openai-responses",
          transport: "sse",
        }),
      ).toMatchObject({
        id: model,
        name,
        provider: "openrouter",
        api: "openai-responses",
        reasoning: false,
        contextWindow: 1_000_000,
        maxTokens: 128_000,
        cost: { input, output },
      });
    },
  );

  it.each([
    {
      name: "public Responses",
      config: OKOU_AUTO,
    },
  ])(
    "reports transport evidence instead of an upstream $name error page",
    async ({ config }) => {
      const page = [
        "<html>",
        "  <head><style global>body{font-family:Arial}.logo{color:#8e8ea0}</style></head>",
        '  <body><svg viewBox="0 0 41 41"><path d="M37.5324 16.8707" /></svg></body>',
        "</html>",
      ].join("\n");
      const providerFetch = vi.fn(() => {
        return Promise.resolve(
          new Response(page, {
            status: 502,
            statusText: "Bad Gateway",
            headers: { "content-type": "text/html; charset=utf-8" },
          }),
        );
      });
      const model = resolvePiAgentModel(config);
      if (!model) {
        throw new Error("Expected a resolvable model");
      }

      const result = await piAgentStreamForConfig(config)(
        model,
        normalizeContext({
          messages: [{ role: "user", content: "hello", timestamp: 1 }],
        }),
        { apiKey: config.apiKey, fetch: providerFetch },
      ).result();

      expect(providerFetch).toHaveBeenCalled();
      expect(result.stopReason).toBe("error");
      const errorMessage = result.errorMessage ?? "";
      expect(errorMessage).toContain("upstream_non_api_response");
      expect(errorMessage).toContain("status=502");
      expect(errorMessage).toContain("content_type=html");
      expect(errorMessage).not.toContain("<html");
      expect(errorMessage).not.toContain("<svg");
      expect(errorMessage).not.toContain("8e8ea0");
    },
  );

  it("uses product admission instead of a second runtime model allowlist", () => {
    expect(
      resolvePiAgentModel({
        provider: "openrouter",
        baseUrl: "https://openrouter.ai/api/v1",
        apiKey: "test-key",
        model: "openai/gpt-5.6-sol",
        dialect: "openai-responses",
        transport: "sse",
      }),
    ).toMatchObject({
      id: "openai/gpt-5.6-sol",
      api: "openai-responses",
      provider: "openrouter",
    });
  });

  it.each([
    { provider: "openrouter", model: "deepseek/deepseek-v4.2-flash" },
    { provider: "unknown", model: "gpt-6-luna" },
    { provider: "openrouter", model: "unknown/model" },
    {
      provider: "openrouter",
      model: "@preset/unknown",
      catalogModel: "unknown-catalog-model",
    },
  ])("fails closed for unknown catalog pair $provider/$model", (config) => {
    expect(
      resolvePiAgentModel({
        ...config,
        baseUrl: "https://example.invalid/v1",
        apiKey: "test-key",
        dialect: "openai-responses",
        transport: "sse",
      }),
    ).toBeNull();
  });

  it.each([
    { dialect: "openai-responses", serviceTier: "fast" },
    { dialect: "openai-responses", serviceTier: "ultrafast" },
  ] as const)(
    "rejects $serviceTier on $dialect before a provider request",
    (policy) => {
      const config = { ...OKOU_AUTO };
      const model = resolvePiAgentModel(config);
      if (!model) throw new Error("Expected a supported standard model");
      // Untyped callers can still tamper with an otherwise valid config. The
      // transport boundary must reject it independently of the internal types.
      Object.defineProperty(config, "serviceTier", {
        value: policy.serviceTier,
      });
      expect(resolvePiAgentModel(config)).toBeNull();
      expect(() => {
        return piAgentStreamForConfig(config)(
          model,
          normalizeContext({
            messages: [],
            tools: [],
          }),
        );
      }).toThrow("service tier");
    },
  );
});
