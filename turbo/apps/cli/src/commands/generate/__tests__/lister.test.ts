import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import chalk from "chalk";
import { DISABLED_PAID_TOOLS_ENV_VAR } from "@okouai/api-contracts/contracts/paid-tools";
import { server } from "../../../mocks/server";
import { createGenerateCommand } from "../index";
import { stubConnectedConnectors } from "../../__tests__/helpers/connector-accounts";
import {
  catalogItem,
  manualAuthMethod,
  stubConnectorCatalog,
} from "../../__tests__/helpers/connector-catalog";
import {
  stubRunConnectorAccountInspection,
  writeRunConnectorAccountContext,
} from "../../__tests__/helpers/run-connector-accounts";

const generateCommand = createGenerateCommand();

const RUN_CONNECTION_ID = "00000000-0000-4000-8000-000000000001";

const CONNECTOR_LABELS: Record<string, string> = {
  elevenlabs: "ElevenLabs",
  fal: "fal.ai",
  hume: "Hume",
  joggai: "JoggAI",
  "luma-ai": "Luma AI",
  minimax: "MiniMax",
  openai: "OpenAI",
  replicate: "Replicate",
  runway: "Runway",
};

const CONNECTOR_GENERATION: Record<string, readonly string[]> = {
  elevenlabs: ["audio"],
  fal: ["image", "video"],
  hume: ["audio"],
  joggai: ["video"],
  "luma-ai": ["image", "video"],
  minimax: ["audio"],
  openai: ["audio", "image", "text"],
  replicate: ["image", "video"],
  runway: ["image", "video"],
};

interface TestConnectorAccount {
  readonly id: string;
  readonly slug: string;
  readonly authMethod: "api-token";
  readonly externalId: string;
  readonly externalUsername: string | null;
  readonly externalEmail: null;
  readonly oauthScopes: null;
  readonly connectionStatus: "connected" | "reconnect-required";
  readonly createdAt: string;
  readonly updatedAt: string;
}

function connector(
  connectorSlug: string,
  externalUsername: string | null = `${connectorSlug}-user`,
): TestConnectorAccount {
  return {
    id: RUN_CONNECTION_ID,
    slug: connectorSlug,
    authMethod: "api-token",
    externalId: `${connectorSlug}-external-id`,
    externalUsername,
    externalEmail: null,
    oauthScopes: null,
    connectionStatus: "connected",
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
  };
}

function stubRunConnectorsWithCatalogSlugs(
  contextPath: string,
  connectors: readonly TestConnectorAccount[],
  catalogConnectorSlugs: readonly string[],
) {
  const connectedBySlug = new Map(
    connectors.map((item) => {
      return [item.slug, item] as const;
    }),
  );
  const visibleConnectorSlugs = new Set([
    ...catalogConnectorSlugs,
    ...connectedBySlug.keys(),
  ]);
  writeRunConnectorAccountContext(
    contextPath,
    [...visibleConnectorSlugs].map((connectorSlug) => {
      return {
        kind: "builtin" as const,
        connectorSlug,
        connectionId: connectedBySlug.get(connectorSlug)?.id ?? null,
      };
    }),
  );
  return [
    stubConnectorCatalog(
      [...visibleConnectorSlugs].map((connectorSlug) => {
        return catalogItem({
          connectorSlug,
          label: CONNECTOR_LABELS[connectorSlug] ?? connectorSlug,
          generation: [...(CONNECTOR_GENERATION[connectorSlug] ?? [])],
          authMethods: [manualAuthMethod()],
        });
      }),
    ),
    stubRunConnectorAccountInspection(
      connectors.map((item) => {
        return {
          missingRequiredFields: [],
          configuredFieldKeys: [],
          kind: "available" as const,
          connectionId: item.id,
          target: { kind: "builtin" as const, connectorSlug: item.slug },
          authMethod: item.authMethod,
          displayName: null,
          externalId: item.externalId,
          externalUsername: item.externalUsername,
          externalEmail: item.externalEmail,
          connectionStatus: item.connectionStatus,
          reconnectReason:
            item.connectionStatus === "reconnect-required"
              ? "authorization_expired_or_revoked"
              : null,
        };
      }),
    ),
  ] as const;
}

function stubRunConnectors(
  contextPath: string,
  connectors: readonly TestConnectorAccount[],
) {
  return stubRunConnectorsWithCatalogSlugs(contextPath, connectors, [
    "fal",
    "luma",
    "luma-ai",
    "openai",
    "replicate",
    "runway",
  ]);
}

describe("okou generate lister", () => {
  const mockExit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});
  let directory = "";
  let contextPath = "";

  beforeEach(() => {
    directory = mkdtempSync(join(tmpdir(), "okou-generate-run-account-"));
    contextPath = join(directory, "context.json");
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
  });

  afterEach(() => {
    mockExit.mockClear();
    mockConsoleLog.mockClear();
    mockConsoleError.mockClear();
    vi.unstubAllEnvs();
    rmSync(directory, { recursive: true, force: true });
  });

  function output(): string {
    return mockConsoleLog.mock.calls.flat().join("\n");
  }

  it("uses Okou branding in generate help", () => {
    let helpOutput = "";
    generateCommand.configureOutput({
      writeOut: (text: string) => {
        helpOutput += text;
      },
    });

    generateCommand.outputHelp();
    expect(helpOutput).toContain("skill:presentation-reverse-template");
    expect(helpOutput).toContain("office/SKILL.md");

    expect(helpOutput).toContain(
      "Generate assets via Okou's built-in pipelines",
    );
    expect(helpOutput).toContain(
      "--provider for Okou or connector execution guidance",
    );
  });

  it("lists ready image generation connectors from exact Run accounts", async () => {
    server.use(
      ...stubRunConnectors(contextPath, [
        connector("fal", "fal-user"),
        connector("openai", "openai-user"),
        connector("replicate", "replicate-user"),
      ]),

      stubConnectedConnectors(["fal", "openai", "replicate"]),
    );

    await generateCommand.parseAsync(["node", "cli", "image"]);

    const text = output();
    expect(text).toContain("Image generation choices for current run");
    expect(text).toContain("Connectors:");
    expect(text).toContain("fal");
    expect(text).toContain("fal.ai");
    expect(text).toContain("@fal-user");
    expect(text).toContain("openai");
    expect(text).toContain("OpenAI");
    expect(text).toContain("@replicate-user");
    expect(text).toContain("Built-in command:");
    expect(text).toContain("Okou  Built-in image generation");
    expect(text).toContain("Built-in image generation");
    expect(text).toContain(
      "Models: Uses the image model selected in Settings › Built-in tools (default gpt-image-2). Available: OpenAI: gpt-image-2.5-flare, gpt-image-2.5-sunburst; fal.ai: gpt-image-2, flux-2-pro, ideogram-4, flux-pro-1.1, flux-pro-1.1-ultra, qwen-image-3, seedream4, nano-banana-2, nano-banana-2-lite",
    );
    expect(text).toContain("Use: okou generate image --provider built-in -h");
    expect(text).not.toContain("Next actions:");
    expect(text).toContain(
      "Use --all to see every image generation candidate.",
    );
  });

  it.each([{ type: "image", tool: "image-generation", provider: "fal" }])(
    "omits disabled built-in $type while retaining a ready connector",
    async ({ type, tool, provider }) => {
      vi.stubEnv(DISABLED_PAID_TOOLS_ENV_VAR, JSON.stringify([tool]));
      server.use(...stubRunConnectors(contextPath, [connector(provider)]));

      await createGenerateCommand().parseAsync(["node", "cli", type]);

      expect(output()).not.toContain("Built-in command:");
      expect(output()).not.toContain("--provider built-in");
      expect(output()).not.toContain("disabled");
      expect(output()).toContain(`@${provider}-user`);
      expect(output()).not.toContain("Available on the current plan");
      expect(mockConsoleError).not.toHaveBeenCalled();
    },
  );

  it("keeps provider discovery available with invalid policy", async () => {
    vi.stubEnv(DISABLED_PAID_TOOLS_ENV_VAR, "invalid");
    server.use(...stubRunConnectors(contextPath, [connector("fal")]));

    await createGenerateCommand().parseAsync(["node", "cli", "image"]);

    expect(output()).not.toContain("Built-in command:");
    expect(output()).not.toContain("--provider built-in");
    expect(output()).toContain("@fal-user");
    expect(mockConsoleError).not.toHaveBeenCalled();
  });

  it("requires a next step to reconnect a generation provider in Web Chat", async () => {
    vi.stubEnv("OKOU_CHAT_THREAD_ID", "22222222-2222-4222-8222-222222222222");
    server.use(
      ...stubRunConnectors(contextPath, [
        {
          ...connector("openai", "openai-user"),
          connectionStatus: "reconnect-required",
        },
      ]),
    );
    await createGenerateCommand().parseAsync(["node", "cli", "image", "--all"]);
    expect(output()).toContain(
      "okou connector search openai --limit 1 --callback-prompt",
    );
    expect(output()).not.toContain("/openai/reconnect/");
  });

  it("shows not-ready candidates and action links with --all", async () => {
    server.use(
      ...stubRunConnectors(contextPath, [
        connector("fal", "fal-user"),
        connector("replicate", "replicate-user"),
        {
          ...connector("openai", "openai-user"),
          connectionStatus: "reconnect-required",
        },
      ]),

      stubConnectedConnectors(["fal", "openai", "replicate"]),
    );

    await generateCommand.parseAsync(["node", "cli", "image", "--all"]);

    const text = output();
    expect(text).toContain("Other image generation connectors");
    expect(text).toContain("Connectors:");
    expect(text).toMatch(/replicate\s+Replicate\s+@replicate-user/u);
    expect(text).toContain("Luma AI");
    expect(text).toContain("not admitted for this run");
    expect(text).toContain("OpenAI");
    expect(text).toContain("connected, reconnect required");
    expect(text).not.toContain("Connect and authorize Luma AI");
    expect(text).toContain(
      `[Reconnect OpenAI](http://localhost:3000/connectors/openai/reconnect/${RUN_CONNECTION_ID})`,
    );
    expect(text).toContain("start a new run");
  });

  it("discovers saved providers outside a run and directs users to inspect accounts", async () => {
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
    server.use(
      stubConnectorCatalog([
        catalogItem({
          connectorSlug: "fal",
          label: "fal.ai",
          generation: ["image"],
        }),
      ]),
      stubConnectedConnectors(["fal"]),
    );

    await generateCommand.parseAsync(["node", "cli", "image"]);

    expect(output()).toContain(
      "Image generation choices (saved-account directory)",
    );
    expect(output()).toContain(
      "saved accounts; inspect with okou connector status fal",
    );
    expect(output()).toContain("Inspect connector status before use");
  });

  it("fails closed when connector-backed discovery has no run projection", async () => {
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
    server.use(
      stubConnectorCatalog([
        catalogItem({
          connectorSlug: "fal",
          label: "fal.ai",
          generation: ["image"],
          authMethods: [manualAuthMethod()],
        }),
      ]),

      stubConnectedConnectors(["fal", "openai", "replicate"]),
    );

    await generateCommand.parseAsync(["node", "cli", "image", "--all"]);

    expect(output()).toContain("run account context unavailable");
    expect(output()).toContain("start a new run");
  });

  it("does not list providers that are absent from the public catalog", async () => {
    server.use(...stubRunConnectorsWithCatalogSlugs(contextPath, [], []));

    await generateCommand.parseAsync(["node", "cli", "text", "--all"]);

    const text = output();
    expect(text).toContain("No ready text generation connectors found.");
    expect(text).not.toContain("bentoml");
    expect(text).not.toContain("/connectors/bentoml");
  });

  it("prints connector guidance from the public catalog when --provider supports the generation type", async () => {
    vi.stubEnv(DISABLED_PAID_TOOLS_ENV_VAR, '["image-generation"]');
    server.use(
      stubConnectorCatalog([
        catalogItem({
          connectorSlug: "replicate",
          label: "Replicate",
          generation: ["image"],
          authMethods: [manualAuthMethod()],
        }),
      ]),
    );

    await createGenerateCommand().parseAsync([
      "node",
      "cli",
      "image",
      "--provider",
      "replicate",
    ]);

    const text = output();
    expect(text).toContain(
      'Replicate (replicate) handles image generation through its own connector skill, not through "okou generate".',
    );
    expect(text).toContain('Use the "replicate" skill in this session.');
    expect(text).toContain("okou connector status replicate");
    expect(text).not.toContain("Built-in command:");
  });

  it("uses the public catalog when --provider names a connector that does not advertise the generation type", async () => {
    server.use(
      stubConnectorCatalog([
        catalogItem({
          connectorSlug: "elevenlabs",
          label: "ElevenLabs",
          generation: ["audio"],
          authMethods: [manualAuthMethod()],
        }),
      ]),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--provider",
      "elevenlabs",
    ]);

    const text = output();
    expect(text).toContain(
      "ElevenLabs (elevenlabs) does not advertise image generation.",
    );
    expect(text).toContain(
      'Run "okou generate image" to see every provider that supports this generation type.',
    );
  });

  it("suggests the built-in presentation command", async () => {
    await generateCommand.parseAsync(["node", "cli", "presentation"]);

    const text = output();
    expect(text).toContain("Presentation generation choices for current run");
    expect(text).not.toContain("Connectors:");
    expect(text).not.toContain(
      "No ready presentation generation connectors found.",
    );
    expect(text).toContain("Built-in command:");
    expect(text).toContain("Built-in presentation generation");
    expect(text).toContain(
      "Returns authoring instructions for the current Run.",
    );
    expect(text).toContain("Use: okou generate presentation -h");
  });

  it("suggests the built-in website command", async () => {
    await generateCommand.parseAsync(["node", "cli", "website"]);

    const text = output();
    expect(text).toContain("Website generation choices for current run");
    expect(text).not.toContain("Connectors:");
    expect(text).not.toContain("No ready website generation connectors found.");
    expect(text).toContain("Built-in command:");
    expect(text).toContain("Built-in website generation");
    expect(text).toContain(
      "Returns authoring instructions for the current Run.",
    );
    expect(text).toContain("Use: okou generate website -h");
    expect(text).toContain("Context:");
    expect(text).toContain(
      "Standalone static website artifacts can be authored locally and published with okou host for a hosted URL.",
    );
    expect(text).toContain(
      "okou host is for static directories with index.html; it is not a general deploy system for apps that need a backend, database, worker, or long-running process.",
    );
    expect(text).toContain(
      "Existing web app changes should usually follow the project's own build, test, and deploy workflow.",
    );
  });

  it.each([
    ["report", "Report", "Built-in report generation"],
    ["docs-design", "Docs design", "Built-in docs design generation"],
    ["poster", "Poster", "Built-in poster generation"],
    [
      "dashboard-design",
      "Dashboard design",
      "Built-in dashboard design generation",
    ],
    [
      "mobile-app-design",
      "Mobile app design",
      "Built-in mobile app design generation",
    ],
  ])("suggests the built-in %s command", async (type, label, commandLabel) => {
    await generateCommand.parseAsync(["node", "cli", type]);

    const text = output();
    expect(text).toContain(`${label} generation choices for current run`);
    expect(text).not.toContain(`No ready ${type} generation connectors found.`);
    expect(text).toContain("Built-in command:");
    expect(text).toContain(commandLabel);
    expect(text).toContain(
      "Returns authoring instructions for the current Run.",
    );
    expect(text).toContain(`Use: okou generate ${type} -h`);
  });

  it("lists music as the public audio connector-backed subtype", async () => {
    server.use(
      ...stubRunConnectorsWithCatalogSlugs(
        contextPath,
        [connector("elevenlabs", "elevenlabs-user")],
        ["elevenlabs", "minimax"],
      ),
    );

    await generateCommand.parseAsync(["node", "cli", "music"]);

    const text = output();
    expect(text).toContain("Music generation choices for current run");
    expect(text).toContain("Connectors:");
    expect(text).toContain("ElevenLabs");
    expect(text).toContain("@elevenlabs-user");
    expect(text).not.toContain("Built-in command:");
  });

  it("uses Okou branding when a subtype has no built-in pipeline", async () => {
    const musicCommand = generateCommand.commands.find((command) => {
      return command.name() === "music";
    });
    let helpOutput = "";
    musicCommand?.configureOutput({
      writeOut: (text: string) => {
        helpOutput += text;
      },
    });

    musicCommand?.outputHelp();
    expect(helpOutput).toContain(
      "Okou does not provide a built-in music pipeline.",
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "music",
      "--provider",
      "built-in",
    ]);
    expect(output()).toContain(
      "Okou has no built-in music generation pipeline.",
    );
  });

  it("rejects unknown generation types via Commander", async () => {
    await expect(
      generateCommand.parseAsync(["node", "cli", "spaceship"]),
    ).rejects.toThrow();
  });
});
