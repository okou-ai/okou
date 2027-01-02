import { createHash } from "node:crypto";
import type { PickedChatThread } from "./chat-run-preparation-facts";
import type { ModelProviderFramework } from "@okouai/api-contracts/contracts/model-provider-types";

export const BUILT_IN_SESSION_CONNECTION_ID = "built-in";

export type SessionFramework = ModelProviderFramework | "pi" | "antigravity";

export interface ChatThreadContinuation {
  readonly admission: {
    readonly runId: string;
    readonly finalizingSourceRunId: string | null;
  };
  readonly sessionHash: string;
  readonly continueSession: boolean;
  readonly recoverHistory: boolean;
}

function computeThreadSessionHash(args: {
  readonly framework: SessionFramework;
  readonly connectionId: string;
}): string {
  return createHash("sha256")
    .update(`${args.framework}\0${args.connectionId}`)
    .digest("hex");
}

export function resolveChatThreadContinuation(
  thread: PickedChatThread,
  args: {
    readonly framework: SessionFramework;
    readonly connectionId: string;
    readonly allowNativeResume: boolean;
    readonly runId: string;
  },
): ChatThreadContinuation {
  const sessionHash = computeThreadSessionHash({
    framework: args.framework,
    connectionId: args.connectionId,
  });
  const hasHistory = args.allowNativeResume && thread.predecessorRunId !== null;
  const continueSession =
    hasHistory &&
    thread.lastSessionHash !== null &&
    thread.lastSessionHash === sessionHash;
  return {
    admission: {
      runId: args.runId,
      finalizingSourceRunId: thread.predecessorRunId,
    },
    sessionHash,
    continueSession,
    recoverHistory: hasHistory && !continueSession,
  };
}
