import { randomUUID } from "node:crypto";
import { webhookGoogleCalendarContract } from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { object, string, type infer as zInfer } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { webhooksGoogleCalendarRoutes } from "../webhooks-google-calendar";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWorkflowsBddApi,
  mockGoogleCalendarConnectorOAuth,
} from "./helpers/api-bdd-workflows";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { executionEnvironment } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const workflows = createWorkflowsBddApi(context);
const runners = createRunsApi(context);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function automations() {
  return setupApp({ context, routes: workflowAutomationsRoutes })(
    workflowAutomationsContract,
  );
}

async function history(actor: ApiTestUser, workflowId: string) {
  const read = await accept(
    setupApp({ context, routes: workflowsRoutes })(
      workflowsDetailContract,
    ).runHistory({
      headers: session(actor),
      params: { workflowId },
      query: {},
    }),
    [200],
  );
  return read.body;
}

async function nextRun(owner: Awaited<ReturnType<typeof publicChatActor>>) {
  const execution = await owner.run(() => {
    return runners.nextReceivedExecution(owner.runnerGroup);
  });
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the automation Run to expose its bound chat");
  }
  return { execution, threadId };
}

test(
  "workflow-automations-060 running a one-time automation binds its chat and records a manual Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const requestedAt = now();
    mockNow(requestedAt);
    const owner = await publicChatActor(context, { clockTime: requestedAt });
    const { actor } = owner;
    const name = `release-agenda-${randomUUID().slice(0, 8)}`;
    const workflowId = await workflows.createWorkflow(actor, { name });
    const client = automations();
    const created = await accept(
      client.create({
        headers: session(actor),
        params: { workflowId },
        body: {
          kind: "schedule",
          enabled: true,
          schedule: {
            type: "once",
            timezone: "Asia/Shanghai",
            atTime: new Date(requestedAt + 86_400_000).toISOString(),
          },
        },
      }),
      [201],
    );
    const { id, nextRunAt } = created.body;
    expect(created.body).toMatchObject({
      enabled: true,
      chatThreadId: null,
      lastRunAt: null,
    });
    await expect(history(actor, workflowId)).resolves.toMatchObject({
      runs: [],
    });
    const receipt = await accept(
      client.run({ headers: session(actor), params: { id } }),
      [201],
    );
    expect(receipt.body.runId).toBeNull();
    const { execution, threadId } = await nextRun(owner);
    expect(receipt.body.chatThreadId).toBe(threadId);
    const createdAt = new Date(requestedAt).toISOString();
    const records = await history(actor, workflowId);
    expect(records).toMatchObject({
      runs: [
        expect.objectContaining({
          id: execution.runId,
          chatThreadId: threadId,
          status: "running",
          trigger: "manual",
          eventType: null,
          createdAt,
        }),
      ],
      nextCursor: null,
    });
    const bound = await accept(
      client.get({ headers: session(actor), params: { id } }),
      [200],
    );
    expect(bound.body).toMatchObject({
      chatThreadId: threadId,
      enabled: false,
      nextRunAt,
      lastRunAt: createdAt,
    });
    expect(execution.prompt).toContain(`/${name}`);
    expect(execution.prompt).toContain("Automation event");
    expect(execution.prompt).toContain(createdAt);
    expect(execution.prompt).toContain(id);
    expect(execution.appendSystemPrompt).toContain("Your name is Okou.");
    const events = await readProjectedChatEvents(context, {
      threadId,
      headers: session(actor),
    });
    const input = events.find((event) => {
      return (
        event.eventType === "input.prompt" && event.runId === execution.runId
      );
    });
    expect(input).toMatchObject({
      userMessage: {
        parts: expect.arrayContaining([
          expect.objectContaining({
            type: "text",
            text: "A manual run of this workflow was requested.",
          }),
        ]),
      },
    });
  },
);

test(
  "workflow-automations-034 a registered Google Calendar change dispatches one event-triggered Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const requestedAt = now();
    const owner = await publicChatActor(context, {
      clockTime: requestedAt,
      optionalEnvironmentNames: [
        "GOOGLE_OAUTH_CLIENT_SECRET",
        "GOOGLE_OAUTH_CLIENT_ID",
      ],
    });
    const { actor } = owner;
    const registration = object({
      id: string(),
      token: string(),
      address: string(),
    });
    const registrations: zInfer<typeof registration>[] = [];
    const calendarOrigin = "https://www.googleapis.com/calendar/v3";
    const resource = `calendar-resource-${randomUUID()}`;
    let changeAvailable = false;
    server.use(
      http.get(`${calendarOrigin}/calendars/:calendarId`, () => {
        return HttpResponse.json({ id: "primary" });
      }),
      http.get(`${calendarOrigin}/calendars/:calendarId/events`, () => {
        return HttpResponse.json({
          items: changeAvailable
            ? [
                {
                  id: "quarterly-release-event",
                  status: "confirmed",
                  summary: "Quarterly release",
                  created: new Date(requestedAt).toISOString(),
                  updated: new Date(requestedAt).toISOString(),
                  start: {
                    dateTime: new Date(requestedAt + 86_400_000).toISOString(),
                  },
                  end: {
                    dateTime: new Date(requestedAt + 90_000_000).toISOString(),
                  },
                },
              ]
            : [],
          nextSyncToken: changeAvailable ? "changed-token" : "initial-token",
        });
      }),
      http.post(
        `${calendarOrigin}/calendars/:calendarId/events/watch`,
        async ({ request }) => {
          const registered = registration.parse(await request.json());
          registrations.push(registered);
          return HttpResponse.json({
            id: registered.id,
            resourceId: resource,
            resourceUri: `${calendarOrigin}/calendars/primary/events`,
            expiration: String(requestedAt + 604_800_000),
          });
        },
      ),
      http.post(`${calendarOrigin}/channels/stop`, () => {
        return new HttpResponse(null, { status: 204 });
      }),
    );
    await owner.run(() => {
      mockGoogleCalendarConnectorOAuth();
      return workflows.connectConnector(actor, "google-calendar");
    });
    const workflowId = await workflows.createWorkflow(actor, {
      name: `calendar-release-${randomUUID().slice(0, 8)}`,
    });
    const automation = await accept(
      automations().create({
        headers: session(actor),
        params: { workflowId },
        body: { kind: "event", eventType: "google-calendar-event-created" },
      }),
      [201],
    );
    await flushWaitUntilForTest();
    expect(automation.body).toMatchObject({
      kind: "event",
      eventType: "google-calendar-event-created",
    });
    const watch = registrations[0];
    if (!watch) {
      throw new Error(
        "Calendar never received the automation watch registration",
      );
    }
    expect(new URL(watch.address).pathname).toBe(
      "/api/webhooks/google-calendar",
    );
    changeAvailable = true;
    const notification = await accept(
      setupApp({ context, routes: webhooksGoogleCalendarRoutes })(
        webhookGoogleCalendarContract,
      ).post({
        body: "",
        extraHeaders: {
          "x-goog-channel-id": watch.id,
          "x-goog-channel-token": watch.token,
          "x-goog-resource-id": resource,
          "x-goog-resource-state": "exists",
          "x-goog-message-number": "2",
        },
      }),
      [200],
    );
    expect(notification.body).toMatchObject({
      success: true,
      dispatched: 1,
      duplicates: 0,
    });
    const { execution, threadId } = await nextRun(owner);
    expect(execution.prompt).toContain("Quarterly release");
    expect(runners.unobservedDispatches(owner.runnerGroup)).toStrictEqual([]);
    await expect(history(actor, workflowId)).resolves.toMatchObject({
      runs: [
        expect.objectContaining({
          id: execution.runId,
          trigger: "event",
          eventType: "google-calendar-event-created",
          chatThreadId: threadId,
        }),
      ],
      nextCursor: null,
    });
  },
);
