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

// The only capability of this Worker is a private, typed RPC binding.
// Neither a task payload nor a database connection crosses a step boundary.
export class ApiTaskWorkflow extends WorkflowEntrypoint<Bindings> {
  override async run(event: WorkflowEvent<unknown>, step: WorkflowStep) {
    const { schedule } = event;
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
