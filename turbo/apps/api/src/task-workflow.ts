import {
  WorkflowEntrypoint,
  type WorkflowEvent,
  type WorkflowStep,
} from "cloudflare:workers";
import type { Service } from "@cloudflare/workers-types";
import type { ApiTaskRunner } from "./worker";

import schedules from "../cron-schedules.json";

interface Bindings {
  readonly TASKS: Service<ApiTaskRunner>;
}

const stepOptions = {
  retries: { limit: 2, delay: "5 seconds", backoff: "exponential" },
  timeout: "50 seconds",
} as const;

// Only an opaque ID crosses this boundary. The database owns the attempt budget.
function taskId(payload: unknown) {
  if (!payload || typeof payload !== "object" || !("apiTask" in payload)) {
    return;
  }
  const id = payload.apiTask;
  if (
    typeof id !== "string" ||
    !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(id)
  ) {
    throw new Error("Invalid API task");
  }
  return id;
}

// The only capability of this Worker is a private, typed RPC binding.
// Neither a task payload nor a database connection crosses a step boundary.
export class ApiTaskWorkflow extends WorkflowEntrypoint<Bindings> {
  async #recover(step: WorkflowStep) {
    let failed = false;
    for (let index = 0; index < 4; index++) {
      const outcome = await step.do(
        `Recover task ${index + 1}`,
        { ...stepOptions, timeout: "100 seconds" },
        async () => {
          return await this.env.TASKS.consumeContinuation();
        },
      );
      if (outcome === "idle") {
        break;
      }
      failed ||= outcome === "failed";
    }
    if (failed) {
      throw new Error("API task requires reconciliation");
    }
  }

  async #resume(step: WorkflowStep, id: string) {
    const result = await step.do(
      "Resume admitted task",
      { ...stepOptions, timeout: "100 seconds" },
      async () => {
        return await this.env.TASKS.consumeContinuation(id);
      },
    );
    if (result === "failed") {
      throw new Error("API task requires reconciliation");
    }
    return result;
  }

  override async run(event: WorkflowEvent<unknown>, step: WorkflowStep) {
    const { schedule } = event;
    const id = schedule ? undefined : taskId(event.payload);
    if (id) {
      return await this.#resume(step, id);
    }
    let continuations = false;
    let progressEnabled = false;
    if (schedule) {
      if (schedule.cron !== schedules["/api/cron/monitor-chat-event-queue"]) {
        throw new Error("Unexpected monitor schedule");
      }
      const admission = await step.do(
        "Admit monitor occurrence",
        stepOptions,
        async () => {
          return await this.env.TASKS.admitMonitor(
            schedule.scheduledTime,
            true,
          );
        },
      );
      continuations =
        typeof admission === "object" && admission.continuations === true;
      progressEnabled =
        typeof admission === "object" && admission.workflowProgress;
    }

    // An operator can also wake the same consumer without creating a new
    // occurrence. Each tick makes progress on prior abandoned admissions.
    const outcomes = [];
    for (let index = 0; index < 4; index++) {
      // Give the new occurrence a slot before scanning the backlog. Even a
      // duplicate tick must still check for work left by an earlier crash.
      const current = index === 0 ? schedule?.scheduledTime : undefined;
      const result = await step.do(
        `Consume monitor ${index + 1}`,
        stepOptions,
        async () => {
          return await this.env.TASKS.consumeMonitor(current);
        },
      );
      if (result !== "idle") {
        outcomes.push(result);
      } else if (current === undefined) {
        break;
      }
    }
    // Progress has its own budget. A failed refresh must not replay a
    // completed monitor or prevent another batch making progress.
    let progressFailed = false;
    if (progressEnabled) {
      for (let index = 0; index < 4; index++) {
        const outcome = await step.do(
          `Refresh workflow progress ${index + 1}`,
          stepOptions,
          async () => {
            return await this.env.TASKS.consumeWorkflowProgress();
          },
        );
        if (outcome === "idle") {
          break;
        }
        progressFailed ||= outcome === "failed";
      }
    }
    if (continuations) {
      await this.#recover(step);
    }
    if (progressFailed) {
      throw new Error("Workflow progress refresh exhausted its attempts");
    }
    if (outcomes.includes("failed")) {
      throw new Error("Queue monitor exhausted its attempts");
    }
    return outcomes;
  }
}

// This script has no routes or workers.dev origin. Keep HTTP closed even if
// the deployment acquires an unintended route.
export const taskOrigin = Object.freeze({
  fetch() {
    return new Response(null, { status: 404 });
  },
});
