import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import type { PickedChatThread } from "./chat-run-preparation-facts";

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
