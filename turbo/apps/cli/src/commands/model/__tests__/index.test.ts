import type { V2ModelsResponse } from "@okouai/api-contracts/contracts/models";
import chalk from "chalk";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { server } from "../../../mocks/server";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { modelCommand } from "../index";

const baseModels: V2ModelsResponse["models"] = [
  {
    id: "auto",
    name: "Okou",
    shortName: "Okou",
    provider: "built-in",
  },
  {
    id: "gpt-6-sol",
    name: "GPT 6 Sol",
    shortName: "GPT 6 Sol",
    provider: "codex",
    efforts: ["medium", "high"],
    tiers: ["priority"],
  },
  {
    id: "gpt-6-sol-mini",
    name: "GPT 6 Sol Mini",
    shortName: "GPT 6 Sol Mini",
    provider: "codex",
    efforts: ["medium", "high"],
    tiers: ["priority"],
  },
  {
    id: "claude-sonnet-5",
    name: "Claude Sonnet 5",
    shortName: "Claude Sonnet 5",
    provider: "claude",
  },
  {
    id: "grok-4.7",
    name: "Grok 4.7",
    shortName: "4.7",
    provider: "grok",
    efforts: ["low", "medium", "high", "xhigh"],
    tiers: ["priority"],
  },
  {
    id: "grok-4.6",
    name: "Grok 4.6",
    shortName: "4.6",
    provider: "grok",
    efforts: ["low", "medium", "high", "xhigh"],
  },
];

const available: V2ModelsResponse = {
  preference: {
    selectedModel: null,
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: null,
  },
  models: baseModels,
};

describe("okou model command", () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  beforeEach(() => {
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    log.mockClear();
    server.use(
      http.get("http://localhost:3000/api/v2/models", () => {
        return HttpResponse.json(available);
      }),
    );
  });
  afterEach(() => {
    return vi.unstubAllEnvs();
  });

  it("lists Auto and connected personal subscription models", async () => {
    await modelCommand.parseAsync(["node", "cli", "ls"]);
    const output = log.mock.calls.flat().join("\n");
    expect(output).toContain("Okou (auto) (default)");
    expect(output).toContain("GPT 6 Sol (gpt-6-sol)");
    expect(output).toContain("Claude Sonnet 5 (claude-sonnet-5)");
    expect(output).toContain(
      "Grok 4.7 (grok-4.7)\n    provider: subscription (Grok; grok)\n    efforts: low, medium, high, xhigh\n    tiers: priority",
    );
    expect(output).toContain("provider: subscription");
    expect(output).toContain("okou model select <model>");
  });

  it.each(["list", "switch"])(
    "guides a Run to the chat command and the user's default setting on %s",
    async (command) => {
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      await modelCommand.parseAsync(["node", "cli", command]);
      const output = log.mock.calls.flat().join("\n");
      expect(output).toContain("okou chat model <model>");
      expect(output).toContain("--thread <id>");
      expect(output).toContain("Settings > Chat > Default model");
      expect(output).not.toContain("okou model select");
    },
  );

  function serveSelection(stored: {
    readonly selectedModel: string | null;
    readonly serviceTier: "priority" | "ultrafast" | null;
  }): { saved?: unknown } {
    const captured: { saved?: unknown } = {};
    server.use(
      http.get("http://localhost:3000/api/v2/models", () => {
        return HttpResponse.json({
          preference: {
            ...stored,
            modelSettings: {},
            selectedImageModel: null,
          },
          models: baseModels,
        });
      }),
      http.put(
        "http://localhost:3000/api/user-model-preference",
        async ({ request }) => {
          const body = (await request.json()) as {
            selectedModel: string | null;
            serviceTier: string | null;
          };
          captured.saved = body;
          return HttpResponse.json({
            ...body,
            modelSettings: {},
            selectedImageModel: null,
            updatedAt: "2026-10-02T00:00:00Z",
          });
        },
      ),
    );
    return captured;
  }

  async function select(...args: string[]): Promise<string> {
    // Commander keeps parsed option values on the command between runs.
    for (const command of modelCommand.commands) {
      command.setOptionValue("priority", undefined);
    }
    await modelCommand.parseAsync(["node", "cli", "select", ...args]);
    return log.mock.calls.flat().join("\n");
  }

  it("explains how to set a new-chat default when a Run tries to select one", async () => {
    vi.stubEnv("OKOU_TOKEN", capturedRunToken());
    const request = serveSelection({ selectedModel: null, serviceTier: null });
    using exit = vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("process-exit");
    });
    using error = vi.spyOn(console, "error").mockImplementation(() => {});
    await expect(select("gpt-6-sol")).rejects.toThrow("process-exit");
    expect(exit).toHaveBeenCalledWith(1);
    const output = error.mock.calls.flat().join("\n");
    expect(output).toContain("Settings > Chat > Default model");
    expect(output).toContain("okou chat model <model>");
    expect(request.saved).toBeUndefined();
  });

  it("selects Auto with predecessor-compatible null intent", async () => {
    const request = serveSelection({
      selectedModel: "gpt-6-sol",
      serviceTier: null,
    });
    const output = await select("auto");
    expect(request.saved).toEqual({ selectedModel: null, serviceTier: null });
    expect(output).toContain("Default model selected: Okou");
  });

  it("selects a subscription model as the default for new chats", async () => {
    const request = serveSelection({ selectedModel: null, serviceTier: null });
    const output = await select("gpt-6-sol");
    expect(request.saved).toEqual({
      selectedModel: "gpt-6-sol",
      serviceTier: null,
    });
    expect(output).toContain("Default model selected: gpt-6-sol");
  });

  it("keeps the saved Fast preference when reselecting the same model", async () => {
    const request = serveSelection({
      selectedModel: "gpt-6-sol",
      serviceTier: "priority",
    });
    const output = await select("gpt-6-sol");
    expect(request.saved).toEqual({
      selectedModel: "gpt-6-sol",
      serviceTier: "priority",
    });
    expect(output).toContain("Service tier: priority");
  });

  it("keeps the saved Fast preference on another subscription model that offers it", async () => {
    const request = serveSelection({
      selectedModel: "gpt-6-sol",
      serviceTier: "priority",
    });
    await select("gpt-6-sol-mini");
    expect(request.saved).toEqual({
      selectedModel: "gpt-6-sol-mini",
      serviceTier: "priority",
    });
  });

  it("saves Fast as a tier on Grok 4.7", async () => {
    const request = serveSelection({ selectedModel: null, serviceTier: null });
    await select("grok-4.7", "--priority");
    expect(request.saved).toEqual({
      selectedModel: "grok-4.7",
      serviceTier: "priority",
    });
  });

  it.each(["claude-sonnet-5", "grok-4.6"])(
    "drops the saved Fast preference when selecting %s",
    async (model) => {
      const request = serveSelection({
        selectedModel: "gpt-6-sol",
        serviceTier: "priority",
      });
      const output = await select(model);
      expect(request.saved).toEqual({
        selectedModel: model,
        serviceTier: null,
      });
      expect(output).not.toContain("Service tier");
    },
  );

  it("keeps the default when the Grok route or requested tier is unavailable", async () => {
    const request = serveSelection({
      selectedModel: "gpt-6-sol",
      serviceTier: "priority",
    });
    const exit = vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("process-exit");
    });
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    try {
      await expect(select("grok-4.6", "--priority")).rejects.toThrow(
        "process-exit",
      );
      expect(error.mock.calls.flat().join("\n")).toContain(
        "Fast mode is unavailable for Grok 4.6",
      );
      server.use(
        http.get("http://localhost:3000/api/v2/models", () => {
          return HttpResponse.json({
            ...available,
            models: baseModels.filter((entry) => {
              return entry.provider !== "grok";
            }),
          });
        }),
      );
      await expect(select("grok-4.7")).rejects.toThrow("process-exit");
      expect(error.mock.calls.flat().join("\n")).toContain(
        "Model is unavailable: grok-4.7",
      );
      expect(request.saved).toBeUndefined();
    } finally {
      exit.mockRestore();
      error.mockRestore();
    }
  });

  it("writes the tier requested by --priority and --no-priority", async () => {
    const enabled = serveSelection({ selectedModel: null, serviceTier: null });
    await select("gpt-6-sol", "--priority");
    expect(enabled.saved).toEqual({
      selectedModel: "gpt-6-sol",
      serviceTier: "priority",
    });

    const disabled = serveSelection({
      selectedModel: "gpt-6-sol",
      serviceTier: "priority",
    });
    await select("gpt-6-sol", "--no-priority");
    expect(disabled.saved).toEqual({
      selectedModel: "gpt-6-sol",
      serviceTier: null,
    });
  });
});
