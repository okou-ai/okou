import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import {
  workflows,
  workflowUserAutomationThreads,
} from "@okouai/db/schema/workflow";
import { command } from "ccstate";
import { and, eq, type SQL } from "drizzle-orm";
import { OAuth2Client } from "google-auth-library";

import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { tapError } from "../utils";
import { AutomationEventSourceTiming } from "./automation-event-source-timing.service";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import { workflowAutomationCanFire$ } from "./workflow-automation-access.service";
import type { AutomationRow } from "./workflow-automation-enqueue.service";
import { ensureWorkflowUserAutomationThread$ } from "./workflow-user-automation-thread.service";
import { automationWorkflowJoinCondition } from "./workflow-visibility";

export interface GoogleEventDispatchCounts {
  readonly dispatched: number;
  readonly duplicates: number;
}

export type GooglePubSubResult =
  | ({
      readonly kind: "ok";
      readonly watchStates: number;
    } & GoogleEventDispatchCounts)
  | { readonly kind: "unauthorized" }
  | { readonly kind: "bad_request"; readonly message: string }
  | { readonly kind: "config_error"; readonly message: string };

const pushSources = {
  gmail: {
    name: "Gmail",
    audience: "GMAIL_PUBSUB_PUSH_AUDIENCE",
    email: "GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  },
  forms: {
    name: "Google Forms",
    audience: "GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE",
    email: "GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  },
  workspace: {
    name: "Google Workspace Events",
    audience: "GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_AUDIENCE",
    email: "GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  },
} as const;

async function verifiedEmail(
  idToken: string,
  audience: string,
  signal: AbortSignal,
): Promise<string | undefined> {
  // On Workers, gaxios' Node transport loses the certificate response's
  // Content-Type, leaving the Google key map as unparsed text.
  const client = new OAuth2Client({
    transporterOptions: { fetchImplementation: globalThis.fetch },
  });
  const ticket = await client.verifyIdToken({ idToken, audience });
  signal.throwIfAborted();
  const payload = ticket.getPayload();
  return payload?.email_verified === true ? payload.email : undefined;
}

export async function verifyGooglePubSubPush(
  source: keyof typeof pushSources,
  authorization: string | null,
  signal: AbortSignal,
): Promise<
  | { readonly kind: "ok" }
  | { readonly kind: "unauthorized" }
  | { readonly kind: "config_error"; readonly message: string }
> {
  const settings = pushSources[source];
  const audience = optionalEnv(settings.audience);
  const expectedEmail = optionalEnv(settings.email);
  if (!audience || !expectedEmail) {
    return {
      kind: "config_error",
      message: `${settings.name} Pub/Sub push OIDC env vars are not configured`,
    };
  }
  if (!authorization?.startsWith("Bearer ")) {
    return { kind: "unauthorized" };
  }
  const email = await tapError(
    verifiedEmail(authorization.slice("Bearer ".length), audience, signal),
  );
  signal.throwIfAborted();
  return email === expectedEmail ? { kind: "ok" } : { kind: "unauthorized" };
}

export interface RawGoogleEventAutomationRow {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly workflowDisplayName: string | null;
  readonly chatThreadId: string | null;
}

export function workflowAutomationThreadJoinCondition() {
  return and(
    eq(workflowUserAutomationThreads.orgId, workflowAutomations.orgId),
    eq(workflowUserAutomationThreads.userId, workflowAutomations.ownerUserId),
    eq(
      workflowUserAutomationThreads.workflowId,
      workflowAutomations.workflowId,
    ),
  );
}

export const loadGoogleEventAutomationRows$ = command(
  async (
    { get, set },
    args: {
      readonly where: SQL | undefined;
      readonly useReadDb?: boolean;
    },
    signal: AbortSignal,
  ): Promise<readonly RawGoogleEventAutomationRow[]> => {
    const db = args.useReadDb ? get(db$) : set(writeDb$);
    const rows = await db
      .select({
        automation: workflowAutomationColumns(),
        workflowName: workflows.name,
        workflowDisplayName: workflows.displayName,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(workflows, automationWorkflowJoinCondition())
      .leftJoin(
        workflowUserAutomationThreads,
        workflowAutomationThreadJoinCondition(),
      )
      .where(args.where);
    signal.throwIfAborted();
    return rows;
  },
);

export const resolveEventAutomationThreads$ = command(
  async (
    { set },
    args: {
      readonly rows: readonly RawGoogleEventAutomationRow[];
      readonly checkCanFire?: boolean;
    },
    signal: AbortSignal,
  ): Promise<readonly (string | null)[]> => {
    const currentTime = nowDate();
    const chatThreadIds: (string | null)[] = [];
    for (const row of args.rows) {
      if (args.checkCanFire !== false) {
        const canFire = await set(
          workflowAutomationCanFire$,
          { automation: row.automation },
          signal,
        );
        signal.throwIfAborted();
        if (!canFire) {
          chatThreadIds.push(null);
          continue;
        }
      }
      const chatThreadId =
        row.chatThreadId ??
        (await set(
          ensureWorkflowUserAutomationThread$,
          {
            orgId: row.automation.orgId,
            userId: row.automation.ownerUserId,
            workflowId: row.automation.workflowId,
            workflowTitle: row.workflowDisplayName ?? row.workflowName,
            currentTime,
          },
          signal,
        ));
      signal.throwIfAborted();
      chatThreadIds.push(chatThreadId);
    }
    return chatThreadIds;
  },
);

export async function dispatchVerifiedGooglePubSubPush<TDecoded, TState>(
  args: {
    readonly source: keyof typeof pushSources;
    readonly timingSource: "gmail" | "google_forms";
    readonly topicEnvVar: string;
    readonly authorization: string | null;
    readonly rawBody: string;
    readonly apiStartTime: number;
    readonly decode: (
      rawBody: string,
    ) =>
      | { readonly kind: "ok"; readonly value: TDecoded }
      | { readonly kind: "bad_request"; readonly message: string };
    readonly loadStates: (args: {
      readonly decoded: TDecoded;
      readonly topicName: string;
    }) => Promise<readonly TState[]>;
    readonly dispatchState: (args: {
      readonly state: TState;
      readonly decoded: TDecoded;
      readonly sourceTiming: AutomationEventSourceTiming;
    }) => Promise<GoogleEventDispatchCounts>;
  },
  signal: AbortSignal,
): Promise<GooglePubSubResult> {
  const auth = await verifyGooglePubSubPush(
    args.source,
    args.authorization,
    signal,
  );
  signal.throwIfAborted();
  if (auth.kind !== "ok") {
    return auth;
  }
  const decoded = args.decode(args.rawBody);
  if (decoded.kind !== "ok") {
    return decoded;
  }
  const topicName = optionalEnv(args.topicEnvVar);
  if (!topicName) {
    return {
      kind: "config_error",
      message: `${args.topicEnvVar} is not configured`,
    };
  }
  const sourceTiming = new AutomationEventSourceTiming(
    args.timingSource,
    args.apiStartTime,
  );
  const states = await sourceTiming.measure(
    "api_dispatch_pre_create_agent_automation_event_load_source_state",
    async () => {
      return await args.loadStates({ decoded: decoded.value, topicName });
    },
  );
  signal.throwIfAborted();
  let dispatched = 0;
  let duplicates = 0;
  for (const state of states) {
    const result = await args.dispatchState({
      state,
      decoded: decoded.value,
      sourceTiming: sourceTiming.fork(),
    });
    signal.throwIfAborted();
    dispatched += result.dispatched;
    duplicates += result.duplicates;
  }
  return {
    kind: "ok",
    watchStates: states.length,
    dispatched,
    duplicates,
  };
}

export interface WatchOwnerScope {
  readonly orgId: string;
  readonly userId: string;
}

export const loadDistinctWatchOwners$ = command(
  async (
    { get, set },
    args: {
      readonly automationWhere: SQL | undefined;
      readonly useReadDb?: boolean;
      readonly loadStateOwners: () => Promise<readonly WatchOwnerScope[]>;
    },
    signal: AbortSignal,
  ): Promise<readonly WatchOwnerScope[]> => {
    const db = args.useReadDb ? get(db$) : set(writeDb$);
    const [automationOwners, stateOwners] = await Promise.all([
      db
        .selectDistinct({
          orgId: workflowAutomations.orgId,
          userId: workflowAutomations.ownerUserId,
        })
        .from(workflowAutomations)
        .where(args.automationWhere),
      args.loadStateOwners(),
    ]);
    signal.throwIfAborted();
    const owners = new Map<string, WatchOwnerScope>();
    for (const owner of [...automationOwners, ...stateOwners]) {
      owners.set(`${owner.orgId}\n${owner.userId}`, owner);
    }
    return [...owners.values()];
  },
);
