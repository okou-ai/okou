import {
  mkdir,
  mkdtemp,
  readFile,
  rm,
  utimes,
  writeFile,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { fauxAssistantMessage } from "@earendil-works/pi-ai";
import { SessionManager } from "@earendil-works/pi-coding-agent";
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

  it("preserves forward references, missing-parent termination and non-parent ids on local continuation", async () => {
    const { runPiOfficialRpcMode } = await import("./rpc");
    const directory = await mkdtemp(join(tmpdir(), "pi-rpc-forward-refs-"));
    onTestFinished(async () => {
      await rm(directory, { force: true, recursive: true });
    });
    const cwd = join(directory, "workspace");
    await mkdir(cwd, { recursive: true });
    const timestamp = "2026-09-05T00:00:00.000Z";
    const history =
      [
        {
          type: "session",
          version: 3,
          id: SESSION_ID,
          timestamp,
          cwd,
        },
        {
          type: "message",
          id: "abandoned-root",
          parentId: null,
          timestamp,
          message: {
            role: "user",
            content: "Abandoned root",
            timestamp: 1,
          },
        },
        {
          type: "custom",
          id: "forward-child",
          parentId: "forward-parent",
          targetId: "forward-child",
          fromId: "forward-child",
          timestamp,
        },
        {
          type: "message",
          id: "forward-parent",
          parentId: "missing-ancestor",
          timestamp,
          message: {
            role: "user",
            content: "Forward branch request",
            timestamp: 2,
          },
        },
        {
          type: "message",
          id: "forward-leaf",
          parentId: "forward-child",
          timestamp,
          message: fauxAssistantMessage("Forward branch reply"),
        },
      ]
        .map((record) => {
          return JSON.stringify(record);
        })
        .join("\n") + "\n";
    await writeFile(join(directory, "session.jsonl"), history);

    let prompt = "";
    let messages: readonly unknown[] = [];
    await expect(
      runPiOfficialRpcMode({
        sessionId: SESSION_ID,
        sessionDir: directory,
        cwd,
        agentDir: join(directory, "agent"),
        appendSystemPrompt: "Current run instructions",
        continueSession: true,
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

    const serialized = JSON.stringify(messages);
    expect(serialized).toContain("Forward branch request");
    expect(serialized).toContain("Forward branch reply");
    expect(serialized).not.toContain("Abandoned root");
    expect(prompt).not.toContain(
      "okou chat messages --output-dir /tmp/okou-chat-history",
    );
  });

  it.each([null, 1, 2])(
    "preserves legacy migration for version %s on local continuation",
    async (version) => {
      const { runPiOfficialRpcMode } = await import("./rpc");
      const directory = await mkdtemp(join(tmpdir(), "pi-rpc-legacy-"));
      onTestFinished(async () => {
        await rm(directory, { force: true, recursive: true });
      });
      const cwd = join(directory, "workspace");
      await mkdir(cwd, { recursive: true });
      const timestamp = "2026-09-05T00:00:00.000Z";
      const sessionFile = join(directory, "legacy.jsonl");
      const history =
        [
          {
            type: "session",
            ...(version === null ? {} : { version }),
            id: SESSION_ID,
            timestamp,
            cwd,
          },
          {
            type: "message",
            ...(version === 2 ? { id: "legacy", parentId: null } : {}),
            timestamp,
            message: {
              role: "hookMessage",
              customType: "legacy-extension",
              content: "Legacy custom entry",
              display: true,
              timestamp: 1,
            },
          },
          {
            type: "message",
            ...(version === 2 ? { id: "answer", parentId: "legacy" } : {}),
            timestamp,
            message: fauxAssistantMessage("Legacy assistant answer"),
          },
        ]
          .map((record) => {
            return JSON.stringify(record);
          })
          .join("\n") + "\n";
      await writeFile(sessionFile, history);

      let messages: readonly unknown[] = [];
      await expect(
        runPiOfficialRpcMode({
          sessionId: SESSION_ID,
          sessionDir: directory,
          cwd,
          agentDir: join(directory, "agent"),
          appendSystemPrompt: null,
          continueSession: true,
          model,
          onContextReady(read) {
            const context = read();
            if (!context) throw new Error("Missing initial context");
            messages = context.messages;
            return vi.fn();
          },
        }),
      ).rejects.toThrow(RPC_MODE_REACHED);

      expect(messages).toMatchObject([
        { role: "custom", customType: "legacy-extension" },
        { role: "assistant" },
      ]);
      const migratedHeaderLine = (await readFile(sessionFile, "utf8")).split(
        "\n",
      )[0];
      expect(
        JSON.parse(migratedHeaderLine ?? "") as { version?: number },
      ).toMatchObject({ id: SESSION_ID, version: 3 });
    },
  );

  it("preserves native continueRecent selection without re-opening or reading unselected histories", async () => {
    const { runPiOfficialRpcMode } = await import("./rpc");
    const directory = await mkdtemp(join(tmpdir(), "pi-rpc-selection-"));
    onTestFinished(async () => {
      await rm(directory, { force: true, recursive: true });
    });
    const cwd = join(directory, "workspace");
    const otherCwd = join(directory, "other-workspace");
    await mkdir(cwd, { recursive: true });
    await mkdir(otherCwd, { recursive: true });
    const timestamp = "2026-09-05T00:00:00.000Z";

    const olderCyclicFile = join(directory, "older-cyclic.jsonl");
    await writeFile(
      olderCyclicFile,
      [
        { type: "session", version: 3, id: "older-cyclic-id", timestamp, cwd },
        {
          type: "message",
          id: "a",
          parentId: "a",
          timestamp,
          message: { role: "user", content: "Older cyclic", timestamp: 1 },
        },
      ]
        .map((record) => {
          return JSON.stringify(record);
        })
        .join("\n") + "\n",
    );

    const newerValidFile = join(directory, "newer-valid.jsonl");
    const validSession = MemoryPiSession.create({ cwd, id: SESSION_ID });
    validSession.appendMessage({
      role: "user",
      content: "Selected native session",
      timestamp: 2,
    });
    await writeFile(newerValidFile, validSession.toJsonl());

    const newestOtherCwdFile = join(directory, "newest-other-cwd.jsonl");
    await writeFile(
      newestOtherCwdFile,
      [
        {
          type: "session",
          version: 3,
          id: "other-cwd-id",
          timestamp,
          cwd: otherCwd,
        },
        {
          type: "message",
          id: "x",
          parentId: "x",
          timestamp,
          message: { role: "user", content: "Other cwd cyclic", timestamp: 3 },
        },
      ]
        .map((record) => {
          return JSON.stringify(record);
        })
        .join("\n") + "\n",
    );

    await utimes(
      olderCyclicFile,
      new Date(1_700_000_000_000),
      new Date(1_700_000_000_000),
    );
    await utimes(
      newerValidFile,
      new Date(1_700_000_010_000),
      new Date(1_700_000_010_000),
    );
    await utimes(
      newestOtherCwdFile,
      new Date(1_700_000_020_000),
      new Date(1_700_000_020_000),
    );

    const continueRecentSpy = vi.spyOn(SessionManager, "continueRecent");
    const openSpy = vi.spyOn(SessionManager, "open");
    onTestFinished(() => {
      continueRecentSpy.mockRestore();
      openSpy.mockRestore();
    });

    const observed: PiPreparationObservation[] = [];
    let messages: readonly unknown[] = [];
    await expect(
      runPiOfficialRpcMode({
        sessionId: SESSION_ID,
        sessionDir: directory,
        cwd,
        agentDir: join(directory, "agent"),
        appendSystemPrompt: null,
        continueSession: true,
        model,
        onContextReady(read) {
          const context = read();
          if (!context) throw new Error("Missing initial context");
          messages = context.messages;
          return vi.fn();
        },
        onPreparationTiming(observation) {
          observed.push(observation);
        },
      }),
    ).rejects.toThrow(RPC_MODE_REACHED);

    expect(continueRecentSpy).toHaveBeenCalledOnce();
    expect(continueRecentSpy).toHaveBeenCalledWith(cwd, directory);
    expect(openSpy).not.toHaveBeenCalled();
    expect(JSON.stringify(messages)).toContain("Selected native session");
    expect(observed).toContainEqual(
      expect.objectContaining({
        phase: "session_manager",
        outcome: "success",
      }),
    );
  });
});
