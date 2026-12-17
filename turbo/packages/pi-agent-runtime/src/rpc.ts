import { readFileSync } from "node:fs";

import {
  createAgentSessionRuntime,
  runRpcMode,
  SessionManager,
  type CreateAgentSessionRuntimeFactory,
} from "@earendil-works/pi-coding-agent";

import {
  parseValidatedPiSessionJsonl,
  validatePiSessionEntries,
} from "./session-validation";
import { createPiAgentSessionForRuntime } from "./session-runtime";
import type { PiPreheatedResourceSnapshot } from "./api-types";
import {
  measurePiPreparation,
  measurePiPreparationSync,
  type PiPreparationObserver,
} from "./preparation-timing";
import type { PiAgentModelConfig } from "./types";

function resolveSessionManager(args: {
  readonly cwd: string;
  readonly sessionDir: string;
  readonly sessionId: string;
  readonly sessionFile?: string;
  readonly continueSession?: boolean;
}): SessionManager {
  if (args.sessionFile === undefined) {
    if (!args.continueSession) {
      return SessionManager.create(args.cwd, args.sessionDir);
    }
    const sessionManager = SessionManager.continueRecent(
      args.cwd,
      args.sessionDir,
    );
    validatePiSessionEntries(sessionManager.getEntries());
    return sessionManager;
  }
  // Keep the read, validation and SDK open synchronous: opening can migrate
  // and rewrite a legacy file. Reject invalid bytes and identity before that.
  const { header } = parseValidatedPiSessionJsonl(
    new TextDecoder("utf-8", { fatal: true }).decode(
      readFileSync(args.sessionFile),
    ),
  );
  if (header.id !== args.sessionId) {
    throw new Error("Pi handoff session id does not match the launch session");
  }
  const sessionManager = SessionManager.open(
    args.sessionFile,
    args.sessionDir,
    args.cwd,
  );
  if (sessionManager.getSessionId() !== args.sessionId) {
    throw new Error("Pi handoff session id does not match the launch session");
  }
  // Validate the actual SDK-loaded entries before any context traversal, too.
  validatePiSessionEntries(sessionManager.getEntries());
  return sessionManager;
}

function createRuntimeFactory(args: {
  readonly continueRecent: boolean;
  readonly sessionRole?: "parent" | "child";
  readonly model: PiAgentModelConfig;
  readonly appendSystemPrompt: string | null;
  readonly resourceSnapshot?: PiPreheatedResourceSnapshot;
  readonly onPreparationTiming?: PiPreparationObserver;
  readonly onSessionCreated: (retainImageHistory: () => void) => void;
}): CreateAgentSessionRuntimeFactory {
  return async ({ cwd, agentDir, sessionManager, sessionStartEvent }) => {
    const created = await createPiAgentSessionForRuntime({
      cwd,
      agentDir,
      sessionManager,
      model: args.model,
      sessionRole: args.sessionRole,
      // continueRecent also creates sessions. Only the initial RPC launch
      // should recover, never an explicit session replacement or fork.
      recoverHistory:
        args.continueRecent &&
        sessionStartEvent === undefined &&
        sessionManager.buildSessionContext().messages.length === 0,
      appendSystemPrompt: args.appendSystemPrompt,
      resourceSnapshot: args.resourceSnapshot,
      onPreparationTiming: args.onPreparationTiming,
      sessionStartEvent,
    });
    args.onSessionCreated(created.retainImageHistory);
    return { ...created, diagnostics: created.services.diagnostics };
  };
}

/** Run Pi's official AgentSession RPC host until stdin closes. */
export async function runPiOfficialRpcMode(args: {
  readonly sessionRole?: "parent" | "child";
  readonly sessionId: string;
  readonly sessionDir: string;
  readonly cwd: string;
  readonly agentDir: string;
  readonly model: PiAgentModelConfig;
  readonly appendSystemPrompt: string | null;
  readonly resourceSnapshot?: PiPreheatedResourceSnapshot;
  /** Sandbox-side session preparation phases. */
  readonly onPreparationTiming?: PiPreparationObserver;
  /** The parent CLI samples the current SDK projection only while a viewer is connected. */
  readonly onContextReady?: (
    read: () =>
      | {
          tokens: number | null;
          contextWindow: number;
          systemPrompt: string;
          messages: readonly unknown[];
        }
      | undefined,
    steer: (message: string) => Promise<void>,
  ) => () => void;
  readonly sessionFile?: string;
  readonly continueSession?: boolean;
}): Promise<never> {
  let retainImageHistory: () => void;
  const createRuntime = createRuntimeFactory({
    ...args,
    continueRecent:
      args.continueSession === true && args.sessionFile === undefined,
    onSessionCreated(retain) {
      retainImageHistory = retain;
    },
  });
  const sessionManager = measurePiPreparationSync(
    args.onPreparationTiming,
    "session_manager",
    () => {
      return resolveSessionManager(args);
    },
  );
  const runtime = await measurePiPreparation(
    args.onPreparationTiming,
    "runtime_initialize",
    () => {
      return createAgentSessionRuntime(createRuntime, {
        cwd: args.cwd,
        agentDir: args.agentDir,
        sessionManager,
      });
    },
  );
  runtime.setBeforeSessionInvalidate(() => {
    const session = runtime.session;
    if (session.isStreaming || session.isCompacting || session.isRetrying) {
      return;
    }
    try {
      retainImageHistory();
    } catch {
      // Retention must not fail a completed answer or expose session content.
      process.stderr.write(
        `${JSON.stringify({ type: "pi_image_history_retention", outcome: "error" })}\n`,
      );
    }
  });
  const stopContext = args.onContextReady?.(
    () => {
      const session = runtime.session;
      const usage = session.getContextUsage();
      if (!usage) return undefined;
      return {
        tokens: usage.tokens,
        contextWindow: usage.contextWindow,
        systemPrompt: session.systemPrompt,
        messages: session.messages,
      };
    },
    async (message) => {
      const session = runtime.session;
      if (!session.isStreaming) throw new Error("No active Pi turn.");
      await session.steer(message);
    },
  );
  try {
    return await runRpcMode(runtime);
  } finally {
    stopContext?.();
  }
}
