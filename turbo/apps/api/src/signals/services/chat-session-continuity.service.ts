import type { NativeContinuation } from "@okouai/api-contracts/contracts/runners";
import type { PickedChatThread } from "./chat-run-preparation-facts";

export const NATIVE_CONTEXT_RECOVERY_PROMPT =
  "This Run did not resume the earlier native conversation context. Before processing the current request, you must run `okou chat messages --output-dir /tmp/okou-chat-history`, read and understand this Thread's earlier messages, and then continue the current request using that context. Chat history files are temporary caches. Store them under `/tmp`, outside personal memory. If removed, synchronize again.";

export interface ChatThreadNativeBinding {
  readonly framework: string | null;
  readonly frameworkSessionId: string | null;
  /** Latest executed predecessor; native readiness also requires the pair above. */
  readonly frameworkSessionRunId: string | null;
}

export interface ChatThreadExecutionSnapshot {
  readonly nativeContinuation: NativeContinuation;
}

export interface ChatThreadContinuation {
  readonly expected: ChatThreadNativeBinding;
  readonly predecessorImageModel: PickedChatThread["predecessorImageModel"];
  /** Revalidated at the actual Run insertion time before launch can commit. */
  readonly admission: {
    readonly runId: string;
    /** Captured before this Run's first claim advances the Thread to itself. */
    readonly finalizingSourceRunId: string | null;
  };
  readonly cloudBrowserEnabled: boolean;
  readonly nativeContinuation: NativeContinuation;
  readonly executionSnapshot: ChatThreadExecutionSnapshot;
}

/** A native binding must cover the same executed predecessor as resource affinity. */
export function resolveChatThreadContinuation(
  thread: PickedChatThread,
  args: {
    readonly cliAgentType: string | null;
    readonly allowNativeResume: boolean;
    readonly admission: ChatThreadContinuation["admission"];
  },
): ChatThreadContinuation {
  const reusable =
    args.allowNativeResume &&
    thread.framework !== null &&
    thread.framework === args.cliAgentType &&
    thread.frameworkSessionId !== null &&
    thread.frameworkSessionRunId !== null;
  const nativeContinuation: NativeContinuation = {
    sessionId: reusable ? thread.frameworkSessionId : null,
    generationRunId: reusable ? thread.frameworkSessionRunId : null,
    // An executed predecessor can lack native initialization while still
    // having durable Chat messages. The Guest also recovers if native-file
    // validation prevents resuming an otherwise current binding.
    recoveryPrompt:
      args.allowNativeResume &&
      (thread.frameworkSessionRunId !== null ||
        thread.frameworkSessionId !== null)
        ? NATIVE_CONTEXT_RECOVERY_PROMPT
        : null,
  };
  return {
    admission: args.admission,
    predecessorImageModel: reusable ? thread.predecessorImageModel : null,
    expected: {
      framework: thread.framework,
      frameworkSessionId: thread.frameworkSessionId,
      frameworkSessionRunId: thread.frameworkSessionRunId,
    },
    cloudBrowserEnabled: thread.cloudBrowserEnabled,
    nativeContinuation,
    executionSnapshot: { nativeContinuation },
  };
}
