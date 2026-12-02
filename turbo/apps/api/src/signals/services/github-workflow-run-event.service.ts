import {
  automationWorkflowJoinCondition,
  dispatchableWorkflowCondition,
} from "./workflow-visibility";
import {
  githubWorkflowRunCompletedEventConfigSchema,
  type GithubWorkflowRunCompletedEventConfig,
  type GithubWorkflowRunConclusion,
} from "@okouai/api-contracts/contracts/workflows";
import { githubInstallations } from "@okouai/db/schema/github-installation";
import {
  workflowGithubProcessedEvents,
  workflows,
  workflowUserAutomationThreads,
} from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import { and, asc, eq } from "drizzle-orm";
import { resolveImmutableDedupeInsert } from "../../lib/immutable-dedupe-insert";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  createAutomationEventSourceTiming,
  type AutomationEventRunTiming,
} from "./automation-event-source-timing.service";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import { workflowAutomationCanFire$ } from "./workflow-automation-access.service";
import type { WorkflowAutomationContext } from "./workflow-automation-context.service";
import type { AutomationRow } from "./workflow-automation-enqueue.service";
import { runWorkflowAutomationNow$ } from "./workflow-automation-run.service";
import { ensureWorkflowUserAutomationThread$ } from "./workflow-user-automation-thread.service";

const log = logger("api:github-workflow-run-event");

interface GithubUser {
  readonly id: number;
  readonly login: string;
  readonly type: string;
}

interface GithubPullRequestRef {
  readonly number: number;
}

export interface GithubWorkflowRunEventPayload {
  readonly action: string;
  readonly workflow_run: {
    readonly id: number;
    readonly workflow_id: number;
    readonly name: string | null;
    readonly path: string;
    readonly run_number: number;
    readonly run_attempt: number;
    readonly status: string;
    readonly conclusion: GithubWorkflowRunConclusion | null;
    readonly head_branch: string | null;
    readonly head_sha: string;
    readonly event: string;
    readonly html_url: string;
    readonly actor: GithubUser | null;
    readonly triggering_actor: GithubUser | null;
    readonly pull_requests: readonly GithubPullRequestRef[];
  };
  readonly repository: {
    readonly id: number;
    readonly full_name: string;
  };
  readonly installation: {
    readonly id: number;
  };
  readonly sender: GithubUser;
}

interface GithubWorkflowRunAutomationCandidate {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly workflowDisplayName: string | null;
  readonly chatThreadId: string | null;
  readonly config: GithubWorkflowRunCompletedEventConfig;
}

interface GithubWorkflowRunAutomationRow {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly chatThreadId: string;
  readonly config: GithubWorkflowRunCompletedEventConfig;
}

function normalized(value: string): string {
  return value.trim().toLowerCase();
}

function matchesNormalizedFilter(
  values: readonly string[] | undefined,
  actualValues: readonly string[],
): boolean {
  if (!values) {
    return true;
  }
  const normalizedActual = new Set(actualValues.map(normalized));
  return values.some((value) => {
    return normalizedActual.has(normalized(value));
  });
}

function workflowRunMatchesConfig(args: {
  readonly config: GithubWorkflowRunCompletedEventConfig;
  readonly payload: GithubWorkflowRunEventPayload;
}): boolean {
  const { filters } = args.config;
  const run = args.payload.workflow_run;
  const conclusion = run.conclusion;
  return (
    conclusion !== null &&
    matchesNormalizedFilter(filters.repositories, [
      args.payload.repository.full_name,
      String(args.payload.repository.id),
    ]) &&
    matchesNormalizedFilter(filters.workflows, [
      String(run.workflow_id),
      ...(run.name === null ? [] : [run.name]),
      run.path,
    ]) &&
    (!filters.conclusions || filters.conclusions.includes(conclusion)) &&
    (!filters.branches ||
      (run.head_branch !== null &&
        filters.branches.includes(run.head_branch))) &&
    (!filters.events || filters.events.includes(run.event)) &&
    matchesNormalizedFilter(
      filters.actors,
      run.actor ? [run.actor.login, String(run.actor.id)] : [],
    )
  );
}

const loadGithubWorkflowRunAutomations$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly GithubWorkflowRunAutomationCandidate[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select({
        automation: workflowAutomationColumns(),
        workflowName: workflows.name,
        workflowDisplayName: workflows.displayName,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(
        workflows,
        and(automationWorkflowJoinCondition(), dispatchableWorkflowCondition()),
      )
      .leftJoin(
        workflowUserAutomationThreads,
        and(
          eq(workflowUserAutomationThreads.orgId, workflowAutomations.orgId),
          eq(
            workflowUserAutomationThreads.userId,
            workflowAutomations.ownerUserId,
          ),
          eq(
            workflowUserAutomationThreads.workflowId,
            workflowAutomations.workflowId,
          ),
        ),
      )
      .where(
        and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.kind, "event"),
          eq(workflowAutomations.eventType, "github-workflow-run-completed"),
        ),
      )
      .orderBy(asc(workflowAutomations.createdAt));
    signal.throwIfAborted();

    const automations: GithubWorkflowRunAutomationCandidate[] = [];
    for (const row of rows) {
      const config = githubWorkflowRunCompletedEventConfigSchema.safeParse(
        row.automation.eventConfig,
      );
      if (!config.success) {
        continue;
      }
      automations.push({
        automation: row.automation,
        workflowName: row.workflowName,
        workflowDisplayName: row.workflowDisplayName,
        chatThreadId: row.chatThreadId,
        config: config.data,
      });
    }
    return automations;
  },
);

function processedDeliveryValues(
  automation: GithubWorkflowRunAutomationRow,
  args: {
    readonly deliveryId: string;
    readonly payload: GithubWorkflowRunEventPayload;
  },
) {
  return {
    automationId: automation.automation.id,
    githubDeliveryId: args.deliveryId,
    repo: args.payload.repository.full_name,
    subjectType: null,
    subjectNumber: null,
    action: args.payload.action,
    labelNameNormalized: null,
  };
}

function githubWorkflowRunTriggerContext(args: {
  readonly automation: GithubWorkflowRunAutomationRow;
  readonly deliveryId: string;
  readonly payload: GithubWorkflowRunEventPayload;
}): WorkflowAutomationContext {
  const run = args.payload.workflow_run;
  const workflowName = run.name ?? run.path;
  return {
    workflowName: args.automation.workflowName,
    eventType: "github-workflow-run-completed",
    trigger: `GitHub Actions workflow "${workflowName}" completed with conclusion "${run.conclusion}" (run ${run.id} attempt ${run.run_attempt}, GitHub webhook delivery ${args.deliveryId}).`,
    notes: [
      "Not included below: jobs, logs, artifacts, and pull request details. Connected GitHub tools and the GitHub API return them.",
    ],
    event: {
      automationId: args.automation.automation.id,
      deliveryId: args.deliveryId,
      event: "workflow_run",
      action: args.payload.action,
      repository: {
        id: args.payload.repository.id,
        fullName: args.payload.repository.full_name,
      },
      workflow: {
        id: run.workflow_id,
        name: run.name,
        path: run.path,
      },
      run: {
        id: run.id,
        number: run.run_number,
        attempt: run.run_attempt,
        status: run.status,
        conclusion: run.conclusion,
        url: run.html_url,
      },
      branch: run.head_branch,
      commitSha: run.head_sha,
      triggeringEvent: run.event,
      actor: run.actor,
      triggeringActor: run.triggering_actor,
      pullRequests: run.pull_requests.map((pullRequest) => {
        return { number: pullRequest.number };
      }),
    },
  };
}

const startGithubWorkflowRunAutomation$ = command(
  async (
    { set },
    args: {
      readonly automation: GithubWorkflowRunAutomationRow;
      readonly deliveryId: string;
      readonly payload: GithubWorkflowRunEventPayload;
      readonly apiStartTime: number;
      readonly timing: AutomationEventRunTiming;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const context = githubWorkflowRunTriggerContext(args);
    await set(
      runWorkflowAutomationNow$,
      {
        automation: args.automation.automation,
        chatThreadId: args.automation.chatThreadId,
        automationContext: context,
        apiStartTime: args.apiStartTime,
        triggerSource: "automation-event",
        timing: args.timing.collectorForRunStart(),
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

const recordGithubWorkflowRunReceipt$ = command(
  async (
    { set },
    automation: GithubWorkflowRunAutomationRow,
    args: {
      readonly deliveryId: string;
      readonly payload: GithubWorkflowRunEventPayload;
    },
    runTiming: AutomationEventRunTiming,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = set(writeDb$);
    const startedAt = performance.now();
    const receiptId = await (async () => {
      const row = resolveImmutableDedupeInsert(
        await settle(
          db
            .insert(workflowGithubProcessedEvents)
            .values({
              ...processedDeliveryValues(automation, args),
              createdAt: nowDate(),
            })
            .returning({ id: workflowGithubProcessedEvents.id }),
        ),
      );
      return row?.id ?? null;
    })().finally(() => {
      runTiming.recordDuration(
        "api_dispatch_pre_create_agent_automation_event_record_processed_event",
        performance.now() - startedAt,
        now(),
      );
    });
    signal.throwIfAborted();
    return receiptId;
  },
);

const resolveMatchedGithubWorkflowRunAutomation$ = command(
  async (
    { set },
    candidate: GithubWorkflowRunAutomationCandidate,
    signal: AbortSignal,
  ): Promise<GithubWorkflowRunAutomationRow | null> => {
    const canFire = await set(
      workflowAutomationCanFire$,
      {
        automation: candidate.automation,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!canFire) {
      return null;
    }
    const chatThreadId =
      candidate.chatThreadId ??
      (await set(
        ensureWorkflowUserAutomationThread$,
        {
          orgId: candidate.automation.orgId,
          userId: candidate.automation.ownerUserId,
          workflowId: candidate.automation.workflowId,
          workflowTitle:
            candidate.workflowDisplayName ?? candidate.workflowName,
          currentTime: nowDate(),
        },
        signal,
      ));
    signal.throwIfAborted();
    return {
      automation: candidate.automation,
      workflowName: candidate.workflowName,
      chatThreadId,
      config: candidate.config,
    };
  },
);

export const dispatchGithubWorkflowRunAutomations$ = command(
  async (
    { set },
    args: {
      readonly deliveryId: string;
      readonly payload: GithubWorkflowRunEventPayload;
      readonly apiStartTime: number;
      readonly backgroundScheduledAt?: number;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly kind: "ok";
    readonly dispatched: number;
    readonly duplicates: number;
  }> => {
    if (
      args.payload.action !== "completed" ||
      args.payload.workflow_run.conclusion === null
    ) {
      return { kind: "ok", dispatched: 0, duplicates: 0 };
    }

    const sourceTiming = createAutomationEventSourceTiming("github", args);

    const db = set(writeDb$);
    const installation = await (async () => {
      const startedAt = now();
      const result = await (async () => {
        const ghInstallationId = String(args.payload.installation.id);
        const [installation] = await db
          .select({ orgId: githubInstallations.orgId })
          .from(githubInstallations)
          .where(
            and(
              eq(githubInstallations.installationId, ghInstallationId),
              eq(githubInstallations.status, "active"),
            ),
          )
          .limit(1);
        return installation ?? null;
      })();
      sourceTiming.recordElapsed(
        "api_dispatch_pre_create_agent_automation_event_load_source_state",
        startedAt,
      );
      return result;
    })();
    signal.throwIfAborted();
    if (!installation) {
      log.debug("Ignoring GitHub workflow run for unbound installation", {
        installationId: String(args.payload.installation.id),
        repository: args.payload.repository.full_name,
        workflowRunId: args.payload.workflow_run.id,
      });
      return { kind: "ok", dispatched: 0, duplicates: 0 };
    }

    const automations = await (async () => {
      const startedAt = now();
      const result = await (async () => {
        return await set(
          loadGithubWorkflowRunAutomations$,
          {
            orgId: installation.orgId,
          },
          signal,
        );
      })();
      sourceTiming.recordElapsed(
        "api_dispatch_pre_create_agent_automation_event_load_automations",
        startedAt,
      );
      return result;
    })();
    signal.throwIfAborted();

    let dispatched = 0;
    let duplicates = 0;
    for (const candidate of automations) {
      const runTiming = sourceTiming.createRunTiming();
      const matches = await runTiming.measure(
        "api_dispatch_pre_create_agent_automation_event_match_automations",
        () => {
          return workflowRunMatchesConfig({
            config: candidate.config,
            payload: args.payload,
          });
        },
      );
      signal.throwIfAborted();
      if (!matches) {
        continue;
      }
      const automation = await set(
        resolveMatchedGithubWorkflowRunAutomation$,
        candidate,
        signal,
      );
      if (!automation) {
        continue;
      }
      const processedId = await set(
        recordGithubWorkflowRunReceipt$,
        automation,
        args,
        runTiming,
        signal,
      );
      if (!processedId) {
        duplicates += 1;
        continue;
      }

      await set(
        startGithubWorkflowRunAutomation$,
        {
          automation,
          deliveryId: args.deliveryId,
          payload: args.payload,
          apiStartTime: args.apiStartTime,
          timing: runTiming,
        },
        signal,
      );
      signal.throwIfAborted();
      dispatched += 1;
    }

    return { kind: "ok", dispatched, duplicates };
  },
);
