import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { describe, expect, it, onTestFinished, vi } from "vitest";

import { MemoryPiSession } from "./session-memory";
import type { PiPreparationObservation } from "./preparation-timing";

const RPC_MODE_REACHED = "rpc-mode-reached";

// Only the terminal RPC loop is replaced: session preparation must run for
// real, because the regression this covers is the sandbox host silently not
// forwarding its preparation observer into `createPiAgentSession`.
vi.mock("@earendil-works/pi-coding-agent", async (importOriginal) => {
  const actual =
    await importOriginal<typeof import("@earendil-works/pi-coding-agent")>();
  return {
    ...actual,
    runRpcMode: () => {
      throw new Error(RPC_MODE_REACHED);
    },
  };
});

const SESSION_ID = "00000000-0000-4000-8000-000000000123";

const model = {
  provider: "openrouter",
  model: "openai/gpt-6-luna",
  dialect: "openai-responses",
  transport: "sse",
  apiKey: "synthetic-key",
  baseUrl: "http://127.0.0.1:1",
} as const;

describe("Pi sandbox RPC preparation", () => {
  it("forwards its preparation observer into the sandbox session it creates", async () => {
    const { runPiOfficialRpcMode } = await import("./rpc");
    const directory = await mkdtemp(join(tmpdir(), "pi-rpc-preparation-"));
    onTestFinished(async () => {
      await rm(directory, { force: true, recursive: true });
    });
    const cwd = join(directory, "workspace");
    await mkdir(cwd, { recursive: true });
    const sessionFile = join(directory, "session.jsonl");
    await writeFile(
      sessionFile,
      MemoryPiSession.create({ cwd, id: SESSION_ID }).toJsonl(),
    );
    const observed: PiPreparationObservation[] = [];
    const stopContext = vi.fn();
    let contextWindow: number | undefined;

    await expect(
      runPiOfficialRpcMode({
        sessionId: SESSION_ID,
        sessionDir: directory,
        sessionFile,
        cwd,
        agentDir: join(directory, "agent"),
        appendSystemPrompt: null,
        model,
        onContextReady(read) {
          contextWindow = read()?.contextWindow;
          return stopContext;
        },
        onPreparationTiming(observation) {
          observed.push(observation);
        },
      }),
    ).rejects.toThrow(RPC_MODE_REACHED);

    expect(contextWindow).toBeGreaterThan(0);
    expect(stopContext).toHaveBeenCalledOnce();
    expect(
      observed.map((observation) => {
        return observation.phase;
      }),
    ).toEqual(
      expect.arrayContaining([
        "session_manager",
        "runtime_initialize",
        "resources_prompt",
        "model_runtime",
        "session_services",
        "resource_loader",
        "session_create",
        "session_finalize",
      ]),
    );
    for (const observation of observed) {
      expect(observation.outcome).toBe("success");
      expect(observation.durationMs).toBeGreaterThanOrEqual(0);
      expect(Number.isFinite(observation.startedAt)).toBe(true);
      expect(Number.isFinite(observation.finishedAt)).toBe(true);
    }
  });

  it.each([
    {
      name: "first turn",
      continueSession: false,
      history: "none",
      recover: false,
    },
    {
      name: "cold Home",
      continueSession: true,
      history: "none",
      recover: true,
    },
    {
      name: "empty session",
      continueSession: true,
      history: "header",
      recover: true,
    },
    {
      name: "resumed conversation",
      continueSession: true,
      history: "messages",
      recover: false,
    },
  ])(
    "prepares the first model context for $name",
    async ({ continueSession, history, recover }) => {
      const { runPiOfficialRpcMode } = await import("./rpc");
      const directory = await mkdtemp(join(tmpdir(), "pi-rpc-continuation-"));
      onTestFinished(async () => {
        await rm(directory, { force: true, recursive: true });
      });
      const cwd = join(directory, "workspace");
      await mkdir(cwd);
      if (history !== "none") {
        const previous = MemoryPiSession.create({ cwd, id: SESSION_ID });
        if (history === "messages") {
          previous.appendMessage({
            role: "user",
            content: "Earlier request",
            timestamp: 1,
          });
        }
        await writeFile(join(directory, "session.jsonl"), previous.toJsonl());
      }

      let prompt = "";
      let messages: readonly unknown[] = [];
      await expect(
        runPiOfficialRpcMode({
          sessionId: SESSION_ID,
          sessionDir: directory,
          cwd,
          agentDir: join(directory, "agent"),
          appendSystemPrompt: "Current run instructions",
          continueSession,
          model,
          onContextReady(read) {
            const context = read();
            if (!context) throw new Error("Missing initial context");
            prompt = context.systemPrompt;
            messages = context.messages;
            return vi.fn();
          },
        }),
      ).rejects.toThrow(RPC_MODE_REACHED);

      expect(prompt).toContain("Current run instructions");
      expect(
        prompt.split("okou chat messages --output-dir /tmp/okou-chat-history"),
      ).toHaveLength(recover ? 2 : 1);
      if (history === "messages") {
        expect(JSON.stringify(messages)).toContain("Earlier request");
      }
    },
  );
});
