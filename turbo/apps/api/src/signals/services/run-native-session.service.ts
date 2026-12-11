import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { nativeThreadBindingSql } from "@okouai/db/operations/native-thread-binding";
import { and, eq, isNull, or } from "drizzle-orm";
import { command } from "ccstate";
import { nativeContinuationSchema } from "@okouai/api-contracts/contracts/runners";
import type { RunEventBatch } from "../../lib/run-events";
import { writeDb$ } from "../external/db";

const nativeSessionId = nativeContinuationSchema.shape.sessionId.unwrap();

function resolveNativeSessionIdentity(
  events: RunEventBatch["events"],
  run: {
    readonly id: string;
    readonly chatThreadId: string | null;
    readonly frameworkSessionId: string | null;
    readonly triggerSource: string | null;
    readonly launchSnapshot: {
      readonly framework: string;
      readonly schemaVersion: number;
    } | null;
  },
): { readonly framework: string; readonly sessionId: string } | undefined {
  const framework = run.launchSnapshot?.framework;
  if (!framework) {
    return undefined;
  }
  const identities = events.flatMap((event) => {
    const value =
      framework === "codex"
        ? event.type === "thread.started"
          ? event.thread_id
          : undefined
        : event.type === "system" && event.subtype === "init"
          ? event.session_id
          : undefined;
    return value === undefined ? [] : [nativeSessionId.parse(value)];
  });
  const sessionId = identities[0];
  if (sessionId === undefined) {
    return undefined;
  }
  const piSessionId =
    run.frameworkSessionId ??
    (run.triggerSource === "proactive" ? run.id : (run.chatThreadId ?? run.id));
  if (
    run.launchSnapshot?.schemaVersion === 5 &&
    framework === "pi" &&
    sessionId !== piSessionId
  ) {
    throw new Error("Pi reported an identity outside its captured launch");
  }
  if (
    identities.some((id) => {
      return id !== sessionId;
    })
  ) {
    throw new Error("Run emitted conflicting native session identities");
  }
  return { framework, sessionId };
}

/** Bind actual Framework initialization, including runs that later fail/cancel. */
export const captureRunNativeSession$ = command(
  async ({ set }, payload: RunEventBatch) => {
    if (
      !payload.events.some((event) => {
        return (
          event.type === "thread.started" ||
          (event.type === "system" && event.subtype === "init")
        );
      })
    ) {
      return;
    }
    const db = set(writeDb$);
    const [run] = await db
      .select({
        id: activeAgentRuns.runId,
        chatThreadId: activeAgentRuns.chatThreadId,
        frameworkSessionId: activeAgentRuns.frameworkSessionId,
        triggerSource: activeAgentRuns.triggerSource,
        launchSnapshot: activeAgentRuns.launchSnapshot,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, payload.runId),
          eq(activeAgentRuns.userId, payload.owner.userId),
          eq(activeAgentRuns.orgId, payload.owner.orgId),
        ),
      )
      .limit(1);
    if (!run) {
      throw new Error("Native session Run owner is unavailable");
    }
    const resolved = resolveNativeSessionIdentity(payload.events, run);
    if (!resolved) {
      return;
    }
    const { framework, sessionId } = resolved;
    // The active row is the identity authority.
    const [captured] = await db
      .update(activeAgentRuns)
      .set({
        framework,
        frameworkSessionId: sessionId,
      })
      .where(
        and(
          eq(activeAgentRuns.runId, run.id),
          eq(activeAgentRuns.userId, payload.owner.userId),
          eq(activeAgentRuns.orgId, payload.owner.orgId),
          or(
            isNull(activeAgentRuns.framework),
            eq(activeAgentRuns.framework, framework),
          ),
          or(
            isNull(activeAgentRuns.frameworkSessionId),
            eq(activeAgentRuns.frameworkSessionId, sessionId),
          ),
        ),
      )
      .returning({ id: activeAgentRuns.runId });
    if (!captured) {
      throw new Error("Run native session identity changed");
    }
    const binding = nativeThreadBindingSql({
      run,
      owner: payload.owner,
      framework,
      sessionId,
    });
    if (binding) {
      await db.execute(binding);
    }
  },
);
