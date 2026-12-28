import { command, state } from "ccstate";
import {
  recordClientTelemetry,
  startClientTelemetryMeasurement,
} from "../../../lib/client-telemetry.ts";
import type { ViewerTransition } from "./model.ts";

function startReload(crashId: string, targetId: string) {
  const measurement = startClientTelemetryMeasurement();
  const operation = {
    event_name: "browser.crash.reload",
    crash_id: crashId,
    attempt_id: crypto.randomUUID(),
  } as const;
  recordClientTelemetry(measurement, operation, "started");
  return {
    targetId,
    crashId,
    finish(outcome: "success" | "error" | "aborted", nextCrashId?: string) {
      recordClientTelemetry(
        measurement,
        {
          ...operation,
          ...(nextCrashId && { next_crash_id: nextCrashId }),
        },
        outcome,
      );
    },
  };
}

/** An acknowledged Page.reload can outlive the action while the viewer is hidden. */
export function createCrashReloadTelemetry() {
  type Attempt = ReturnType<typeof startReload>;
  const pending$ = state<Attempt | null>(null);
  const begin$ = command(({ get, set }, crashId: string, targetId: string) => {
    get(pending$)?.finish("aborted");
    const attempt = startReload(crashId, targetId);
    set(pending$, attempt);
    return attempt;
  });
  const finish$ = command(
    (
      { get, set },
      attempt: Attempt,
      outcome: "success" | "error" | "aborted",
      nextCrashId?: string,
    ) => {
      if (get(pending$) === attempt) {
        set(pending$, null);
        attempt.finish(outcome, nextCrashId);
      }
    },
  );
  const observe$ = command(({ get, set }, event: ViewerTransition) => {
    const attempt = get(pending$);
    if (!attempt) {
      return;
    }
    if (event.type === "streaming") {
      set(finish$, attempt, "success");
    } else if (
      event.type === "closed" ||
      event.type === "reset" ||
      event.type === "target-lost" ||
      (event.type === "select" && event.targetId !== attempt.targetId)
    ) {
      set(finish$, attempt, "aborted");
    } else if (
      event.type === "failed" ||
      event.type === "disconnected" ||
      event.type === "discovery-failed" ||
      event.type === "image-failed"
    ) {
      // Resuming a paused viewer can publish the original error again.
      const nextCrashId = event.error.crash?.id;
      if (nextCrashId !== attempt.crashId) {
        set(finish$, attempt, "error", nextCrashId);
      }
    }
  });
  return { begin$, finish$, observe$ };
}
