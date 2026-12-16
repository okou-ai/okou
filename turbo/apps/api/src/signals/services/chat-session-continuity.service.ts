import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import type { PickedChatThread } from "./chat-run-preparation-facts";

export const NATIVE_CONTEXT_RECOVERY_PROMPT =
  "This Run did not resume the earlier native conversation context. Before processing the current request, you must run `okou chat messages --output-dir /tmp/okou-chat-history`, read and understand this Thread's earlier messages, and then continue the current request using that context. Chat history files are temporary caches. Store them under `/tmp`, outside personal memory. If removed, synchronize again.";

export interface ChatThreadContinuation {
  readonly admission: {
    readonly runId: string;
    readonly finalizingSourceRunId: string | null;
  };
  readonly continueSession: boolean;
  readonly recoverHistory: boolean;
}

function modelFamily(model: string) {
  if (isAutoSelectedModel(model)) {
    return "auto";
  }
  // Older selected-model annotations can include a vendor prefix.
  const name = model.slice(model.lastIndexOf("/") + 1).toLowerCase();
  for (const family of ["claude", "gpt", "gemini", "deepseek", "minimax"]) {
    if (name.startsWith(`${family}-`)) {
      return family;
    }
  }
  return model;
}

export function resolveChatThreadContinuation(
  thread: PickedChatThread,
  args: {
    readonly selectedModel: string;
    readonly allowNativeResume: boolean;
    readonly runId: string;
  },
): ChatThreadContinuation {
  const hasHistory = args.allowNativeResume && thread.predecessorRunId !== null;
  const continueSession =
    hasHistory &&
    thread.previousModel !== null &&
    modelFamily(thread.previousModel) === modelFamily(args.selectedModel);
  return {
    admission: {
      runId: args.runId,
      finalizingSourceRunId: thread.predecessorRunId,
    },
    continueSession,
    recoverHistory: hasHistory && !continueSession,
  };
}
