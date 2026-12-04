import { command } from "ccstate";
import { env } from "../../lib/env";
import {
  marketingRewardEventHash,
  marketingRewardEventReceiptSchema,
  marketingRewardSourceEventSchema,
  type MarketingRewardSourceEvent,
} from "../../lib/marketing-reward-events";
import { nowDate } from "../../lib/time";

import { settle } from "../utils";
import {
  claimBackgroundJob$,
  transitionBackgroundJob$,
} from "./background-job-command.service";
import { MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION } from "./marketing-reward-event-publication";

import {
  ATOM_WORKFLOW_EVENT_JOB_KIND,
  atomWorkflowEventJobId,
} from "./workflow-reward-source-publication";

interface EventDestination {
  readonly kind: typeof ATOM_WORKFLOW_EVENT_JOB_KIND;
  readonly url: URL;
  readonly secret: string;
}

export function atomWorkflowEventDestination(): EventDestination | undefined {
  const origin = env("ATOM_WORKFLOW_EVENTS_ORIGIN");
  const secret = env("ATOM_WORKFLOW_EVENTS_SECRET");
  if (origin && secret) {
    return {
      kind: ATOM_WORKFLOW_EVENT_JOB_KIND,
      url: new URL("/api/internal/workflow-events", origin),
      secret,
    };
  }
  return undefined;
}

const requestEventReceipt$ = command(
  async (
    _,
    args: {
      readonly event: MarketingRewardSourceEvent;
      readonly destination: EventDestination;
    },
    signal: AbortSignal,
  ) => {
    const { event } = args;
    const response = await fetch(args.destination.url, {
      method: "POST",
      redirect: "error",
      headers: {
        authorization: `Bearer ${args.destination.secret}`,
        "content-type": "application/json",
      },
      body: JSON.stringify(event),
      signal,
    });
    signal.throwIfAborted();
    if (response.status !== 200) {
      throw new Error("Event destination did not acknowledge storage");
    }
    const receipt = marketingRewardEventReceiptSchema.parse(
      await response.json(),
    );
    signal.throwIfAborted();
    if (
      receipt.eventId !== event.id ||
      receipt.environment !== event.environment ||
      receipt.hash !== marketingRewardEventHash(event)
    ) {
      throw new Error("Event receipt does not match the fact");
    }
    return receipt;
  },
);

const deliverEventVersion$ = command(
  async (
    { set },
    args: {
      readonly destination: EventDestination;
      readonly handlerVersion: 1 | 2 | 3 | 4 | 5 | 6;
      readonly jobId?: string;
      readonly maxJobs?: number;
    },
    signal: AbortSignal,
  ): Promise<{ readonly processed: number }> => {
    let processed = 0;
    while (processed < (args.maxJobs ?? 10)) {
      const job = await set(
        claimBackgroundJob$,
        {
          kind: args.destination.kind,
          handlerVersion: args.handlerVersion,
          jobId: args.jobId,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!job) {
        break;
      }
      const event = marketingRewardSourceEventSchema.parse(job.input);
      const matchesSource =
        event.type === "workflow.run-completed" &&
        atomWorkflowEventJobId(event.id) === job.id;
      if (
        event.version !== job.handlerVersion ||
        !matchesSource ||
        event.orgId !== job.orgId ||
        event.userId !== job.userId ||
        event.environment !== env("ENV")
      ) {
        throw new Error("Reward source event does not match its durable owner");
      }
      const attempt = await settle(
        set(
          requestEventReceipt$,
          { event, destination: args.destination },
          AbortSignal.any([signal, AbortSignal.timeout(5000)]),
        ),
        signal,
      );
      signal.throwIfAborted();
      processed += 1;
      if (!attempt.ok) {
        // Keep unacknowledged facts recoverable. Never persist provider bodies,
        // credentials or transport errors that could contain sensitive values.
        await set(
          transitionBackgroundJob$,
          job,
          {
            kind: "retry",
            error: "Event destination did not acknowledge storage",
            availableAt: new Date(
              nowDate().getTime() +
                Math.min(
                  15 * 60_000,
                  30_000 * 2 ** Math.min(job.failureCount, 5),
                ),
            ),
          },
          signal,
        );
        signal.throwIfAborted();
        break;
      }
      // Local write failures remain visible. If completion is uncertain, the
      // existing lease recovery sends the same fact and recovers its receipt.
      await set(
        transitionBackgroundJob$,
        job,
        { kind: "complete", checkpoint: { receipt: attempt.value } },
        signal,
      );
      signal.throwIfAborted();
    }
    return { processed };
  },
);

export const deliverAtomWorkflowEvents$ = command(
  async (
    { set },
    args: { readonly sourceEventId?: string },
    signal: AbortSignal,
  ) => {
    const destination = atomWorkflowEventDestination();
    if (!destination) {
      return { processed: 0 };
    }
    return await set(
      deliverEventVersion$,
      {
        destination,
        handlerVersion: MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION,
        jobId: args.sourceEventId
          ? atomWorkflowEventJobId(args.sourceEventId)
          : undefined,
      },
      signal,
    );
  },
);
