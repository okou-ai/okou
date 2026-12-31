import { randomUUID } from "node:crypto";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { webhookGoogleCalendarContract } from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { object, string } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { connectorAccountRoutes } from "../connector-accounts";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { webhooksGoogleCalendarRoutes } from "../webhooks-google-calendar";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createWorkflowsBddApi,
  mockGoogleCalendarConnectorOAuth,
} from "./helpers/api-bdd-workflows";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";
import type { ApiTestUser } from "./helpers/api-bdd";

const context = testContext();
const reads = createWorkflowsBddApi(context);
const runners = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const runSelections = createRunConnectorSelectionHelper(context);
const automations = setupApp({ context, routes: workflowAutomationsRoutes })(
  workflowAutomationsContract,
);
const catalog = setupApp({ context, routes: workflowsRoutes })(
  workflowsCollectionContract,
);
const workflows = setupApp({ context, routes: workflowsRoutes })(
  workflowsDetailContract,
);
const calendar = setupApp({ context, routes: webhooksGoogleCalendarRoutes })(
  webhookGoogleCalendarContract,
);
const runConnectorAccountsApi = setupApp({
  context,
  routes: runConnectorAccountRoutes,
})(runConnectorAccountsContract);
const connectorAccountsApi = setupApp({
  context,
  routes: connectorAccountRoutes,
})(connectorAccountsContract);
const watchSchema = object({
  id: string(),
  token: string(),
  address: string(),
});
const origin = "https://www.googleapis.com/calendar/v3";

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function threadOf(execution: RunnerExecutionInput) {
  const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the dispatch to name its shared workflow chat");
  }
  return threadId;
}

function calendarProvider(requestedAt: number) {
  const watches: { id: string; token: string; resource: string }[] = [];
  const state: {
    items: object[];
    stopStatus: number;
    stops: (string | null)[];
  } = { items: [], stopStatus: 204, stops: [] };
  server.use(
    http.get(`${origin}/calendars/:id`, () => {
      return HttpResponse.json({ id: "primary" });
    }),
    http.get(`${origin}/calendars/:id/events`, () => {
      return HttpResponse.json({
        items: state.items,
        nextSyncToken: "calendar-cursor",
      });
    }),
    http.post(`${origin}/calendars/:id/events/watch`, async ({ request }) => {
      const watch = watchSchema.parse(await request.json());
      const resource = `resource-${watch.id}`;
      watches.push({ id: watch.id, token: watch.token, resource });
      return HttpResponse.json({
        id: watch.id,
        resourceId: resource,
        resourceUri: `${origin}/calendars/primary/events`,
        expiration: String(requestedAt + 7 * 86_400_000),
      });
    }),
    http.post(`${origin}/channels/stop`, ({ request }) => {
      state.stops.push(request.headers.get("authorization"));
      return new HttpResponse(null, { status: state.stopStatus });
    }),
  );
  function event(
    summary: string,
    revision: number,
    responseStatus = "needsAction",
  ) {
    const organizer = { email: "owner@example.com", self: true };
    return {
      id: "business-planning",
      summary,
      etag: `revision-${revision}`,
      status: "confirmed",
      organizer,
      attendees: [
        { ...organizer, organizer: true, responseStatus: "accepted" },
        { email: "guest@example.com", responseStatus },
      ],
      created: new Date(requestedAt + 1000).toISOString(),
      updated: new Date(requestedAt + 1000 * revision).toISOString(),
      start: { dateTime: new Date(requestedAt + 86_400_000).toISOString() },
      end: { dateTime: new Date(requestedAt + 90_000_000).toISOString() },
    };
  }
  function push(number: number, watchIndex = 0) {
    const watch = watches[watchIndex];
    if (!watch) {
      throw new Error("Expected the Calendar watch");
    }
    return calendar.post({
      body: "",
      extraHeaders: {
        "x-goog-channel-id": watch.id,
        "x-goog-channel-token": watch.token,
        "x-goog-resource-id": watch.resource,
        "x-goog-resource-state": "exists",
        "x-goog-message-number": String(number),
      },
    });
  }
  return { state, event, push, pushWatch: push };
}

type CalendarEvent =
  | "google-calendar-event-created"
  | "google-calendar-event-updated"
  | "google-calendar-event-cancelled";

async function calendarWorkflow(baseline?: string, precedingRevision = 1) {
  const requestedAt = now();
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    clockTime: requestedAt,
    optionalEnvironmentNames: [
      "GOOGLE_OAUTH_CLIENT_SECRET",
      "GOOGLE_OAUTH_CLIENT_ID",
    ],
  });
  const actor = owner.actor;
  const provider = calendarProvider(requestedAt);
  if (baseline) {
    provider.state.items = [provider.event(baseline, precedingRevision)];
  }
  const workflowId = await reads.createWorkflow(actor, {
    name: `planning-${randomUUID().slice(0, 8)}`,
  });
  await owner.run(() => {
    mockGoogleCalendarConnectorOAuth();
    return reads.connectConnector(actor, "google-calendar");
  });
  async function create(eventType: CalendarEvent) {
    const result = await accept(
      automations.create({
        headers: session(actor),
        params: { workflowId },
        body: { kind: "event", eventType },
      }),
      [201],
    );
    return result.body.id;
  }
  async function push(number: number) {
    const result = await accept(provider.push(number), [200]);
    return result.body;
  }
  async function next() {
    const result = await runners.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(result.runId, result.sandboxToken);
    return result;
  }
  return {
    ...provider,
    actor,
    owner,
    workflowId,
    create,
    push,
    next,
  };
}

type CalendarWorkflow = Awaited<ReturnType<typeof calendarWorkflow>>;

async function expectEventPrompt(
  flow: CalendarWorkflow,
  execution: RunnerExecutionInput,
  text: string,
) {
  const events = await readProjectedChatEvents(context, {
    threadId: threadOf(execution),
    headers: session(flow.actor),
  });
  expect(events).toContainEqual(
    expect.objectContaining({
      runId: execution.runId,
      userMessage: {
        parts: expect.arrayContaining([
          expect.objectContaining({ type: "text", text }),
        ]),
        version: 1,
      },
    }),
  );
}

function expectChangedFields(
  execution: RunnerExecutionInput,
  fields: string[],
) {
  const data = execution.prompt.split("Event data:\n")[1]?.split("\n\n")[0];
  if (!data) {
    throw new Error("Expected Calendar event data in the automation prompt");
  }
  expect(JSON.parse(data)).toMatchObject({ changedFields: fields });
}

const dispatchedOnce = Object.freeze({
  success: true,
  watchStates: 1,
  dispatched: 1,
  duplicates: 0,
});

test(
  "webhooks-google-calendar-007 dispatches a new event and accepts a delivery retry without a second Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await calendarWorkflow();
    await createConnectorBddApi(context).updateFeatureSwitches(flow.actor, {
      _googleCalendarOAuthRemediation: true,
    });
    await flow.create("google-calendar-event-created");
    flow.state.items = [flow.event("Planning", 2)];
    await expect(flow.push(2)).resolves.toStrictEqual(dispatchedOnce);
    const execution = await flow.next();
    expect(execution.platformEnvironment.OKOU_GOOGLE_CALENDAR_MCP_ONLY).toBe(
      "1",
    );
    expect(execution.appendSystemPrompt).toContain(
      "google-workspace-calendar-mcp",
    );
    await expectEventPrompt(
      flow,
      execution,
      'Google Calendar event "Planning" was created.',
    );
    const current = await accept(
      runConnectorAccountsApi.list({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
        query: {},
      }),
      [200],
    );
    expect(current.body.accounts).toStrictEqual([
      expect.objectContaining({
        target: { kind: "builtin", connectorSlug: "google-calendar" },
        enabled: true,
        isCurrent: true,
        isDefault: true,
      }),
    ]);
    const [calendarAccount] = current.body.accounts;
    if (!calendarAccount) {
      throw new Error("Expected Google Calendar account in run inventory");
    }
    const impact = await accept(
      connectorAccountsApi.deletionImpact({
        headers: session(flow.actor),
        params: { connectionId: calendarAccount.connectionId },
        query: { kind: "builtin", connectorSlug: "google-calendar" },
      }),
      [200],
    );
    expect(impact.body).toStrictEqual({
      connectionId: calendarAccount.connectionId,
      explicitSelectionCount: 0,
      hasSibling: false,
    });
    await expect(flow.push(2)).resolves.toMatchObject({
      dispatched: 0,
      duplicates: 0,
    });
    expect(runners.unobservedDispatches(flow.owner.runnerGroup)).toStrictEqual(
      [],
    );
  },
);

test(
  "webhooks-google-calendar-018 (1/2) dispatches a Calendar revision and ignores another notification for it",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await calendarWorkflow("Existing");
    await flow.create("google-calendar-event-updated");
    flow.state.items = [flow.event("Existing updated", 2)];
    await expect(flow.push(2)).resolves.toMatchObject({ dispatched: 1 });
    const first = await flow.next();
    expectChangedFields(first, ["etag", "summary", "updated"]);
    await expectEventPrompt(
      flow,
      first,
      'Google Calendar event "Existing updated" was updated.',
    );
    await expect(flow.push(3)).resolves.toMatchObject({
      dispatched: 0,
      duplicates: 0,
    });
    expect(runners.unobservedDispatches(flow.owner.runnerGroup)).toStrictEqual(
      [],
    );
  },
);

test(
  "webhooks-google-calendar-018 (2/2) admits a newer revision after the preceding revision was synchronized",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await calendarWorkflow("Existing updated", 2);
    await flow.create("google-calendar-event-updated");
    flow.state.items = [flow.event("Existing updated again", 3, "accepted")];
    await expect(flow.push(2)).resolves.toMatchObject({ dispatched: 1 });
    const execution = await flow.next();
    expectChangedFields(execution, ["attendees", "etag", "summary", "updated"]);
    await expectEventPrompt(
      flow,
      execution,
      'Google Calendar event "Existing updated again" was updated.',
    );
    expect(runners.unobservedDispatches(flow.owner.runnerGroup)).toStrictEqual(
      [],
    );
  },
);

test("webhooks-google-calendar-022 detects only real changes without an etag or update time", async () => {
  const flow = await calendarWorkflow();
  const event = {
    id: "business-planning",
    organizer: { email: "owner@example.com", self: true },
  };
  flow.state.items = [event];
  await flow.create("google-calendar-event-updated");
  await expect(flow.push(2)).resolves.toMatchObject({
    dispatched: 0,
    duplicates: 0,
  });
  expect(runners.unobservedDispatches(flow.owner.runnerGroup)).toStrictEqual(
    [],
  );

  flow.state.items = [{ ...event, organizer: { email: "new@example.com" } }];
  await expect(flow.push(3)).resolves.toStrictEqual(dispatchedOnce);
  expectChangedFields(await flow.next(), ["organizer"]);
});

test(
  "webhooks-google-calendar-019 delivers a minimal cancellation once and does not treat it as an update",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await calendarWorkflow("Existing");
    await flow.create("google-calendar-event-cancelled");
    await flow.create("google-calendar-event-updated");
    flow.state.items = [{ id: "business-planning", status: "cancelled" }];
    await expect(flow.push(2)).resolves.toStrictEqual(dispatchedOnce);
    const execution = await flow.next();
    await expectEventPrompt(
      flow,
      execution,
      "A Google Calendar event was cancelled.",
    );
    await expect(flow.push(3)).resolves.toMatchObject({
      dispatched: 0,
      duplicates: 0,
    });
    expect(runners.unobservedDispatches(flow.owner.runnerGroup)).toStrictEqual(
      [],
    );
  },
);

async function automationChain(maxAutonomyBudget: number) {
  const { actor } = await reads.setupWorkflowOrg({ maxAutonomyBudget });
  const group = await runners.configureRunnerGroup();
  const owner = publicRunOwner(context, actor);
  const workflowId = await reads.createWorkflow(actor, {
    name: `hourly-review-${randomUUID().slice(0, 8)}`,
  });
  const schedule = {
    kind: "schedule" as const,
    enabled: true,
    schedule: { type: "loop" as const, intervalSeconds: 3600 },
  };
  function create(headers: { authorization: string }) {
    return automations.create({
      headers,
      params: { workflowId },
      body: schedule,
    });
  }
  async function run(id: string) {
    await accept(
      automations.run({ headers: session(actor), params: { id } }),
      [201],
    );
    const execution = await runners.nextReceivedExecution(group);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return execution;
  }
  async function stop(execution: RunnerExecutionInput) {
    await runners.requestCancelRun(actor, execution.runId, [200]);
    await callbacks.requestAgentComplete(
      { runId: execution.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
  }
  const root = (await accept(create(session(actor)), [201])).body.id;
  const rootRun = await run(root);
  const first = (
    await accept(
      create({ authorization: `Bearer ${okouTokenFromExecution(rootRun)}` }),
      [201],
    )
  ).body.id;
  await stop(rootRun);
  const firstRun = await run(first);
  return { actor, workflowId, root, rootRun, first, firstRun, create, stop };
}

test(
  "workflow-automations-065 (1/2) admits both delegated automation creations from a budget of two",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const chain = await automationChain(2);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(chain.firstRun)}`,
    };
    const second = (await accept(chain.create(headers), [201])).body.id;
    expect(second).not.toBe(chain.first);
    const all = await accept(
      automations.list({
        headers: session(chain.actor),
        params: { workflowId: chain.workflowId },
      }),
      [200],
    );
    expect(
      all.body
        .map(({ id }) => {
          return id;
        })
        .sort(),
    ).toStrictEqual([chain.root, chain.first, second].sort());
    await chain.stop(chain.firstRun);
  },
);

test(
  "workflow-automations-065 (2/2) refuses further public actions from a delegated Run at zero budget",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, workflowId, root, rootRun, first, firstRun, create, stop } =
      await automationChain(1);
    await accept(
      automations.disable({ headers: session(actor), params: { id: first } }),
      [200],
    );
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(firstRun)}`,
    };
    const denied = { error: { code: "AUTONOMY_BUDGET_EXHAUSTED" } };
    await expect(accept(create(headers), [409])).resolves.toMatchObject({
      body: denied,
    });
    await expect(
      accept(automations.enable({ headers, params: { id: first } }), [409]),
    ).resolves.toMatchObject({ body: denied });
    const query = { scope: "workspace" as const };
    const before = await accept(
      catalog.list({ headers: session(actor), query }),
      [200],
    );
    await expect(
      accept(workflows.copy({ headers, params: { workflowId } }), [409]),
    ).resolves.toMatchObject({ body: denied });
    await expect(
      accept(catalog.list({ headers: session(actor), query }), [200]),
    ).resolves.toMatchObject({ body: before.body });
    const all = await accept(
      automations.list({ headers: session(actor), params: { workflowId } }),
      [200],
    );
    expect(
      all.body
        .map(({ id }) => {
          return id;
        })
        .sort(),
    ).toStrictEqual([root, first].sort());
    expect(
      all.body.find(({ id }) => {
        return id === first;
      }),
    ).toMatchObject({ enabled: false });
    await accept(automations.run({ headers, params: { id: root } }), [201]);
    await stop(firstRun);
    const events = await readProjectedChatEvents(context, {
      threadId: threadOf(rootRun),
      headers: session(actor),
    });
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "input.rejected",
        error: "autonomy_budget_exhausted",
      }),
    );
    const linked = new Set(
      events.flatMap((event) => {
        return event.eventType === "input.prompt" && event.runId
          ? [event.runId]
          : [];
      }),
    );
    expect(linked).toStrictEqual(new Set([rootRun.runId, firstRun.runId]));
  },
);

test(
  "webhooks-google-calendar-009 retires the old watch when Google rejects stop and dispatches the selected account",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await calendarWorkflow();
    await flow.create("google-calendar-event-created");
    flow.state.stopStatus = 500;
    await flow.owner.run(() => {
      mockGoogleCalendarConnectorOAuth({
        subject: "selected-calendar-member",
        email: "selected-calendar@example.test",
        accessToken: "selected-calendar-token",
      });
      return reads.connectConnector(flow.actor, "google-calendar");
    });
    const headers = session(flow.actor);
    const [accounts, thread] = await Promise.all([
      createConnectorBddApi(context).listBuiltinConnectorAccounts(
        flow.actor,
        "google-calendar",
      ),
      accept(
        workflows.chatThread({
          headers,
          params: { workflowId: flow.workflowId },
        }),
        [200],
      ),
    ]);
    expect(accounts).toHaveLength(2);
    const selected = accounts.find(({ isDefault }) => {
      return !isDefault;
    });
    if (!selected) {
      throw new Error("Expected a distinct Calendar account");
    }
    await runSelections.select(
      flow.actor,
      thread.body.chatThreadId,
      {
        target: { kind: "builtin", connectorSlug: "google-calendar" },
        connectionId: selected.id,
      },
      { bootstrapOrg: false, model: flow.owner.model },
    );
    expect(flow.state.stops).toStrictEqual(["Bearer calendar-access-token"]);

    const title = "Review the upcoming release";
    flow.state.items = [flow.event(title, 1)];
    const retired = await accept(flow.pushWatch(1), [401]);
    expect(retired.body).toStrictEqual({ error: "Unauthorized" });
    expect(runners.receivedDispatches(flow.owner.runnerGroup)).toStrictEqual(
      [],
    );

    const redirected = await accept(flow.pushWatch(1, 1), [200]);
    expect(redirected.body).toStrictEqual(dispatchedOnce);
    const execution = await flow.next();
    expect(
      execution.secretConnectorMetadataMap?.GOOGLE_CALENDAR_TOKEN,
    ).toStrictEqual({
      sourceType: "connector",
      sourceId: selected.id,
    });
    expect(threadOf(execution)).toBe(thread.body.chatThreadId);
    expect(execution.prompt).toContain(title);
  },
);
