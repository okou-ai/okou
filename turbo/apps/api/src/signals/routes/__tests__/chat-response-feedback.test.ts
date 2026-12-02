import { randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import {
  GetObjectCommand,
  ListObjectsV2Command,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { chatEventRowSchema } from "@okouai/api-contracts/contracts/chat-event-rows";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  cronProjectChatEventSearchContract,
  cronRetainChatEventsContract,
  cronSnapshotChatEventsContract,
} from "@okouai/api-contracts/contracts/cron";
import {
  chatResponseFeedbackContract,
  type ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { chatResponseFeedbackRoutes } from "../chat-response-feedback";
import { chatThreadRoutes } from "../chat-threads";
import { cronProjectChatEventSearchRoutes } from "../cron-project-chat-event-search";
import { cronRetainChatEventsRoutes } from "../cron-retain-chat-events";
import { cronSnapshotChatEventsRoutes } from "../cron-snapshot-chat-events";
import { sharedThreadRoutes } from "../shared-threads";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise, onRejection } from "../../utils";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const clerk = createRouteMocks(context).clerk;
const positive: ChatResponseFeedbackRequest = Object.freeze({
  rating: "up",
  reasons: [],
  comment: "",
});

const POSTHOG_HOST = "https://posthog.example.test";
const POSTHOG_KEY = "phc_test_feedback_ingestion";

function installFeedbackCapture() {
  mockEnv("ENV", "production");
  mockEnv("POSTHOG_HOST", POSTHOG_HOST);
  mockEnv("POSTHOG_KEY", POSTHOG_KEY);
  const events: unknown[] = [];
  server.use(
    http.post(`${POSTHOG_HOST}/capture/`, async ({ request }) => {
      events.push(await request.json());
      return HttpResponse.json({ status: 1 });
    }),
  );
  return events;
}

function client() {
  return setupApp({ context, routes: chatResponseFeedbackRoutes })(
    chatResponseFeedbackContract,
  );
}

function authenticate(actor: ApiTestUser) {
  clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return { authorization: "Bearer clerk-session" };
}

async function enableFeedback(actor: ApiTestUser, enabled = true) {
  if (!actor.orgId) {
    throw new Error("Expected a feedback workspace");
  }
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    {
      [FeatureSwitchKey.ChatResponseFeedback]: enabled,
    },
  );
}

async function expectDenied(
  headers: { readonly authorization?: string },
  params: { readonly threadId: string; readonly runId: string },
  status: 401 | 403 | 404,
  feedback: ChatResponseFeedbackRequest = positive,
) {
  const api = client();
  await accept(api.list({ headers, params: { threadId: params.threadId } }), [
    status,
  ]);
  await accept(api.upsert({ headers, params, body: feedback }), [status]);
  const removed = await accept(api.remove({ headers, params }), [status]);
  return removed.body;
}

function installArchiveStorage() {
  const objects = new Map<string, Buffer>();
  context.mocks.s3.send.mockImplementation((request: unknown) => {
    if (request instanceof PutObjectCommand) {
      const { Bucket, Key, Body } = request.input;
      if (!Bucket || !Key || !Buffer.isBuffer(Body)) {
        throw new Error("Expected snapshot upload bytes and object identity");
      }
      objects.set(`${Bucket}/${Key}`, Buffer.from(Body));
      return Promise.resolve({});
    }
    if (request instanceof GetObjectCommand) {
      const body = objects.get(`${request.input.Bucket}/${request.input.Key}`);
      if (!body) {
        throw new Error("Requested snapshot object was not uploaded");
      }
      return Promise.resolve({
        Body: Readable.from([body]),
        ContentLength: body.length,
      });
    }
    if (request instanceof ListObjectsV2Command) {
      return Promise.resolve({ Contents: [], IsTruncated: false });
    }
    throw new Error("Unexpected snapshot storage request");
  });
  server.use(
    http.get("https://r2.example.com/storage/archive.tar.gz", ({ request }) => {
      const key = new URL(request.url).searchParams.get("object");
      const body = key === null ? undefined : objects.get(key);
      if (!body) {
        return new HttpResponse(null, { status: 404 });
      }
      return new HttpResponse(new Uint8Array(body), {
        headers: {
          "content-type": "application/x-ndjson",
          "content-encoding": "gzip",
        },
      });
    }),
  );
}

async function completeResponseRun(
  owned: Awaited<ReturnType<typeof publicChatActor>>,
  run: { readonly runId: string; readonly threadId: string },
) {
  const response = await owned.run(async () => {
    const execution = await owned.executionInput(run.runId);
    const sandboxHeaders = {
      authorization: `Bearer ${execution.sandboxToken}`,
    };
    const webhooks = createWebhookCallbackApi(context);
    await webhooks.requestAgentEvents(
      {
        runId: run.runId,
        events: [
          {
            type: "system",
            subtype: "init",
            session_id: run.threadId,
            sequenceNumber: 0,
          },
          {
            type: "assistant",
            sequenceNumber: 1,
            message: {
              content: [
                { type: "text", text: "An intermediate assistant response." },
              ],
            },
          },
          {
            type: "assistant",
            sequenceNumber: 2,
            message: {
              content: [
                { type: "text", text: "A persisted assistant response." },
              ],
            },
          },
          {
            type: "result",
            sequenceNumber: 3,
            result: "A persisted assistant response.",
          },
        ],
      },
      sandboxHeaders,
      [200],
    );
    await webhooks.requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 0,
        lastEventSequence: 3,
        completion: {
          cliAgentType: "claude-code",
          cliAgentSessionId: run.threadId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      sandboxHeaders,
      [200],
    );
    await flushWaitUntilForTest();
    const page = await chat.listThreadEvents(owned.actor, run.threadId);
    const event = page.events.find((candidate) => {
      return (
        candidate.eventType === "output.message" &&
        candidate.runId === run.runId &&
        candidate.content === "A persisted assistant response."
      );
    });
    if (!event) {
      throw new Error("Expected a persisted assistant output.message");
    }
    return { ...run, responseEventId: event.id, events: page.events };
  });
  return { owned, ...response };
}

async function completedResponse(
  options: {
    readonly actor?: ApiTestUser;
    readonly clockTime?: () => number;
  } = {},
) {
  const owned = await publicChatActor(context, options);
  const run = await owned.run(() => {
    return runs.createThreadRun(owned.actor, {
      prompt: "Give a short response for feedback",
      model: "claude-fable-5-1",
    });
  });
  const response = await completeResponseRun(owned, run);
  owned.ownsFeatureSwitches();
  await enableFeedback(owned.actor);
  return response;
}

describe("chat response feedback", () => {
  it("mirrors saved, replaced, and removed feedback to PostHog without publishing reads or rejected writes", async () => {
    const fixture = await completedResponse();
    await fixture.owned.run(async () => {
      const events = installFeedbackCapture();
      const { actor } = fixture.owned;
      const headers = authenticate(actor);
      const params = { threadId: fixture.threadId, runId: fixture.runId };
      const negative: ChatResponseFeedbackRequest = {
        rating: "down",
        reasons: ["inaccurate", "incomplete"],
        comment: "The answer omitted the supporting evidence.",
      };
      const api = client();
      mockNow(new Date("2026-12-02T08:00:00.000Z"));
      await accept(api.upsert({ headers, params, body: positive }), [200]);
      mockNow(new Date("2026-12-02T08:00:01.000Z"));
      await accept(api.upsert({ headers, params, body: negative }), [200]);
      const saved = await accept(
        api.list({ headers, params: { threadId: fixture.threadId } }),
        [200],
      );
      expect(saved.body.feedback).toStrictEqual([
        { runId: fixture.runId, ...negative },
      ]);
      mockNow(new Date("2026-12-02T08:00:02.000Z"));
      await accept(api.remove({ headers, params }), [204]);
      const removed = await accept(
        api.list({ headers, params: { threadId: fixture.threadId } }),
        [200],
      );
      expect(removed.body.feedback).toStrictEqual([]);
      const missing = { ...params, runId: randomUUID() };
      await accept(
        api.upsert({ headers, params: missing, body: positive }),
        [404],
      );
      await accept(api.remove({ headers, params: missing }), [404]);
      await flushWaitUntilForTest();

      const properties = {
        org_id: actor.orgId,
        thread_id: fixture.threadId,
        run_id: fixture.runId,
        source: "api",
        surface: "chat_thread",
        environment: "production",
        $geoip_disable: true,
      };
      const event = {
        api_key: POSTHOG_KEY,
        event: "chat_response_feedback_changed",
        distinct_id: actor.userId,
      };
      expect(events).toStrictEqual([
        {
          ...event,
          timestamp: "2026-12-02T08:00:00.000Z",
          properties: { ...properties, operation: "set", ...positive },
        },
        {
          ...event,
          timestamp: "2026-12-02T08:00:01.000Z",
          properties: { ...properties, operation: "set", ...negative },
        },
        {
          ...event,
          timestamp: "2026-12-02T08:00:02.000Z",
          properties: {
            ...properties,
            operation: "remove",
            rating: null,
            reasons: [],
            comment: "",
          },
        },
      ]);
    });
  });

  it.each(["set", "remove"] as const)(
    "returns confirmed %s feedback before PostHog finishes receiving it",
    async (operation) => {
      const fixture = await completedResponse();
      await fixture.owned.run(async () => {
        const { actor } = fixture.owned;
        const headers = authenticate(actor);
        const params = { threadId: fixture.threadId, runId: fixture.runId };
        const api = client();
        if (operation === "remove") {
          await accept(api.upsert({ headers, params, body: positive }), [200]);
        }
        installFeedbackCapture();
        const received = createDeferredPromise<Request>(context.signal);
        const release = createDeferredPromise<void>(context.signal);
        server.use(
          http.post(`${POSTHOG_HOST}/capture/`, async ({ request }) => {
            received.resolve(request);
            await release.promise;
            return HttpResponse.json({ status: 1 });
          }),
        );
        await onRejection(
          (async () => {
            if (operation === "set") {
              const saved = await accept(
                api.upsert({ headers, params, body: positive }),
                [200],
              );
              expect(saved.body).toStrictEqual({
                runId: fixture.runId,
                ...positive,
              });
            } else {
              await accept(api.remove({ headers, params }), [204]);
            }
            const request = await received.promise;
            expect(request.signal.aborted).toBeFalsy();
            const restored = await accept(
              api.list({ headers, params: { threadId: fixture.threadId } }),
              [200],
            );
            expect(restored.body.feedback).toStrictEqual(
              operation === "set"
                ? [{ runId: fixture.runId, ...positive }]
                : [],
            );
          })(),
          () => {
            release.resolve();
          },
        );
        release.resolve();
        await flushWaitUntilForTest();
      });
    },
  );

  it.each(["http", "network"] as const)(
    "preserves saved feedback and removal when PostHog has a %s failure",
    async (failure) => {
      const fixture = await completedResponse();
      await fixture.owned.run(async () => {
        installFeedbackCapture();
        const received: unknown[] = [];
        server.use(
          http.post(`${POSTHOG_HOST}/capture/`, async ({ request }) => {
            received.push(await request.json());
            return failure === "http"
              ? new HttpResponse(null, { status: 503 })
              : HttpResponse.error();
          }),
        );
        const { actor } = fixture.owned;
        const headers = authenticate(actor);
        const params = { threadId: fixture.threadId, runId: fixture.runId };
        const api = client();
        await accept(api.upsert({ headers, params, body: positive }), [200]);
        await flushWaitUntilForTest();
        const saved = await accept(
          api.list({ headers, params: { threadId: fixture.threadId } }),
          [200],
        );
        expect(saved.body.feedback).toStrictEqual([
          { runId: fixture.runId, ...positive },
        ]);
        await accept(api.remove({ headers, params }), [204]);
        await flushWaitUntilForTest();
        const removed = await accept(
          api.list({ headers, params: { threadId: fixture.threadId } }),
          [200],
        );
        expect(removed.body.feedback).toStrictEqual([]);
        expect(received).toHaveLength(2);
      });
    },
  );

  it("keeps capture optional and isolates non-production feedback", async () => {
    const fixture = await completedResponse();
    await fixture.owned.run(async () => {
      const events = installFeedbackCapture();
      const headers = authenticate(fixture.owned.actor);
      const params = { threadId: fixture.threadId, runId: fixture.runId };
      const api = client();
      for (const environment of ["preview", "development"] as const) {
        mockEnv("ENV", environment);
        await accept(api.upsert({ headers, params, body: positive }), [200]);
        await accept(api.remove({ headers, params }), [204]);
      }
      mockEnv("ENV", "production");
      mockEnv("POSTHOG_KEY", undefined);
      await accept(api.upsert({ headers, params, body: positive }), [200]);
      await accept(api.remove({ headers, params }), [204]);
      await flushWaitUntilForTest();
      expect(events).toStrictEqual([]);
      const removed = await accept(
        api.list({ headers, params: { threadId: fixture.threadId } }),
        [200],
      );
      expect(removed.body.feedback).toStrictEqual([]);
    });
  });

  it("requires authentication and an organization and stays default-off outside staff workspaces", async () => {
    const params = { threadId: randomUUID(), runId: randomUUID() };
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    await expectDenied({}, params, 401);

    clerk.session(`user_${randomUUID()}`, null);
    await expectDenied({ authorization: "Bearer clerk-session" }, params, 401);

    for (const orgRole of ["org:admin", "org:member"] as const) {
      const actor = bdd.user({ orgId: `org_${randomUUID()}`, orgRole });
      const denied = await expectDenied(authenticate(actor), params, 403);
      expect(denied).toMatchObject({ error: { code: "FORBIDDEN" } });
    }
  });

  it("enables feedback by default for staff and honors a personal opt-out", async () => {
    const orgId = createUniqueStaffOrgIdFixture();
    const actor = bdd.user({ orgId });
    const fixture = await completedResponse({ actor });
    await fixture.owned.run(async () => {
      await deleteFeatureSwitchesForUser(context, { ...actor, orgId });
      const headers = authenticate(actor);
      const params = { threadId: fixture.threadId, runId: fixture.runId };
      const api = client();
      const saved = await accept(
        api.upsert({ headers, params, body: positive }),
        [200],
      );
      expect(saved.body).toStrictEqual({ runId: fixture.runId, ...positive });
      await enableFeedback(actor, false);
      await expectDenied(headers, params, 403);
      await deleteFeatureSwitchesForUser(context, { ...actor, orgId });
      const restored = await accept(
        api.list({ headers, params: { threadId: fixture.threadId } }),
        [200],
      );
      expect(restored.body.feedback).toStrictEqual([
        { runId: fixture.runId, ...positive },
      ]);
    });
  });

  it("restores, replaces, and repeat-safely removes run feedback without changing chat history or invoking the model", async () => {
    const fixture = await completedResponse();
    await fixture.owned.run(async () => {
      const { actor } = fixture.owned;
      const params = { threadId: fixture.threadId, runId: fixture.runId };
      const dispatches = runs.receivedDispatches(fixture.owned.runnerGroup);
      const negative: ChatResponseFeedbackRequest = {
        rating: "down",
        reasons: [
          "inaccurate",
          "instructions",
          "incomplete",
          "formatting",
          "slow",
          "other",
        ],
        comment: "x".repeat(2000),
      };
      const empty = await accept(
        client().list({
          headers: authenticate(actor),
          params: { threadId: fixture.threadId },
        }),
        [200],
      );
      expect(empty.body).toStrictEqual({ feedback: [] });

      const headers = authenticate(actor);
      const saved = await Promise.all(
        [0, 1].map(async () => {
          return await accept(
            client().upsert({ headers, params, body: negative }),
            [200],
          );
        }),
      );
      for (const result of saved) {
        expect(result.body).toStrictEqual({
          runId: fixture.runId,
          ...negative,
        });
      }
      const restored = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(restored.body).toStrictEqual({
        feedback: [{ runId: fixture.runId, ...negative }],
      });
      expect(restored.headers.get("cache-control")).toBe("private, no-store");

      await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: {
            ...positive,
            comment: "x".repeat(2001),
          },
        }),
        [400],
      );
      const preserved = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(preserved.body).toStrictEqual(restored.body);

      const changed = await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: positive,
        }),
        [200],
      );
      expect(changed.body).toStrictEqual({
        runId: fixture.runId,
        ...positive,
      });
      const updated = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(updated.body).toStrictEqual({
        feedback: [{ runId: fixture.runId, ...positive }],
      });

      await enableFeedback(actor, false);
      await expectDenied(authenticate(actor), params, 403, negative);
      await enableFeedback(actor);
      const reenabled = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(reenabled.body).toStrictEqual(updated.body);

      await accept(
        client().remove({ headers: authenticate(actor), params }),
        [204],
      );
      await accept(
        client().remove({ headers: authenticate(actor), params }),
        [204],
      );
      const cleared = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(cleared.body).toStrictEqual({ feedback: [] });
      await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: negative,
        }),
        [200],
      );
      const resaved = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(resaved.body).toStrictEqual(restored.body);
      await flushWaitUntilForTest();
      expect(
        (await chat.listThreadEvents(actor, fixture.threadId)).events,
      ).toStrictEqual(fixture.events);
      expect(runs.receivedDispatches(fixture.owned.runnerGroup)).toStrictEqual(
        dispatches,
      );
      expect((await runs.readRun(actor, fixture.runId)).status).toBe(
        "completed",
      );
    });
  });

  it("preserves and edits run feedback after the authenticated snapshot and retention lifecycle", async () => {
    const app = await setupApp({
      context,
      routes: [
        ...chatThreadRoutes,
        ...cronProjectChatEventSearchRoutes,
        ...cronSnapshotChatEventsRoutes,
        ...cronRetainChatEventsRoutes,
      ],
      isolatePg: true,
    });
    let clockTime = now() - 31 * 24 * 60 * 60 * 1000;
    const fixture = await completedResponse({
      clockTime: () => {
        return clockTime;
      },
    });
    const params = { threadId: fixture.threadId, runId: fixture.runId };
    const originalRows = await fixture.owned.run(async () => {
      const { actor } = fixture.owned;
      await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: positive,
        }),
        [200],
      );
      return await chat.listThreadEventRows(actor, fixture.threadId);
    });
    const response = originalRows.find((row) => {
      return row.id === fixture.responseEventId;
    });
    if (!response) {
      throw new Error("Expected the response returned by the normal Run");
    }
    clockTime = now();
    installArchiveStorage();
    await fixture.owned.run(async () => {
      const { actor } = fixture.owned;
      const cronHeaders = { authorization: "Bearer test-cron-secret" };
      await accept(
        app(cronProjectChatEventSearchContract).project({
          headers: cronHeaders,
        }),
        [200],
      );
      await accept(
        app(cronSnapshotChatEventsContract).snapshot({ headers: cronHeaders }),
        [200],
      );
      const events = app(chatThreadEventsContract);
      const snapshot = await accept(
        events.snapshot({
          headers: authenticate(actor),
          params: { threadId: fixture.threadId },
        }),
        [200],
      );
      const downloaded = await fetch(snapshot.body.url);
      expect(downloaded.status).toBe(200);
      const archivedRows = (await downloaded.text())
        .trimEnd()
        .split("\n")
        .map((line) => {
          return chatEventRowSchema.parse(JSON.parse(line));
        });
      expect(archivedRows).toStrictEqual(originalRows);
      const responseCursor = {
        sinceSeqId: response.seqId,
        sinceEventId: response.id,
      };
      await accept(
        events.rows({
          headers: authenticate(actor),
          params: { threadId: fixture.threadId },
          query: responseCursor,
        }),
        [200],
      );

      await accept(
        app(cronRetainChatEventsContract).retain({ headers: cronHeaders }),
        [200],
      );
      await accept(
        events.rows({
          headers: authenticate(actor),
          params: { threadId: fixture.threadId },
          query: responseCursor,
        }),
        [410],
      );
      const preserved = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(preserved.body).toStrictEqual({
        feedback: [{ runId: fixture.runId, ...positive }],
      });
      const negative: ChatResponseFeedbackRequest = {
        rating: "down",
        reasons: ["inaccurate"],
        comment: "This archived answer needs a correction.",
      };
      const updated = await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: negative,
        }),
        [200],
      );
      expect(updated.body).toStrictEqual({
        runId: fixture.runId,
        ...negative,
      });
      for (const viewer of [
        bdd.user({ orgId: actor.orgId }),
        bdd.user({ userId: actor.userId, orgId: `org_${randomUUID()}` }),
      ]) {
        await enableFeedback(viewer);
        await expectDenied(authenticate(viewer), params, 404);
      }
      await accept(
        client().remove({ headers: authenticate(actor), params }),
        [204],
      );
      await accept(
        client().remove({ headers: authenticate(actor), params }),
        [204],
      );
      const cleared = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(cleared.body).toStrictEqual({ feedback: [] });
      await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: positive,
        }),
        [200],
      );
      const restored = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(restored.body).toStrictEqual(preserved.body);
      const history = await fetch(snapshot.body.url);
      expect(history.status).toBe(200);
      const restoredRows = (await history.text())
        .trimEnd()
        .split("\n")
        .map((line) => {
          return chatEventRowSchema.parse(JSON.parse(line));
        });
      expect(restoredRows).toStrictEqual(originalRows);
      await chat.deleteThread(actor, fixture.threadId);
      await expectDenied(authenticate(actor), params, 404);
    });
  });

  it("shares one rating across a run's assistant outputs and keeps another run's rating independent", async () => {
    const fixture = await completedResponse();
    await fixture.owned.run(async () => {
      const { actor } = fixture.owned;
      const params = { threadId: fixture.threadId, runId: fixture.runId };
      const outputs = fixture.events.filter((event) => {
        return event.eventType === "output.message";
      });
      expect(outputs).toMatchObject([
        {
          runId: fixture.runId,
          content: "An intermediate assistant response.",
        },
        {
          runId: fixture.runId,
          content: "A persisted assistant response.",
        },
      ]);
      const negative: ChatResponseFeedbackRequest = {
        rating: "down",
        reasons: ["incomplete"],
        comment: "The whole response needs more detail.",
      };
      await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: positive,
        }),
        [200],
      );
      const replaced = await accept(
        client().upsert({
          headers: authenticate(actor),
          params,
          body: negative,
        }),
        [200],
      );
      expect(replaced.body).toStrictEqual({
        runId: fixture.runId,
        ...negative,
      });
      const single = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(single.body).toStrictEqual({
        feedback: [{ runId: fixture.runId, ...negative }],
      });

      const second = await runs.createThreadRun(actor, {
        threadId: fixture.threadId,
        prompt: "Give another response in the same chat",
        model: "claude-fable-5-1",
      });
      await fixture.owned.executionInput(second.runId);
      const beforeOutput = await chat.listThreadEvents(actor, fixture.threadId);
      expect(
        beforeOutput.events.filter((event) => {
          return event.eventType === "output.message";
        }),
      ).toStrictEqual(outputs);
      const secondSaved = await accept(
        client().upsert({
          headers: authenticate(actor),
          params: { threadId: fixture.threadId, runId: second.runId },
          body: positive,
        }),
        [200],
      );
      expect(secondSaved.body).toStrictEqual({
        runId: second.runId,
        ...positive,
      });
      const independent = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(independent.body.feedback).toHaveLength(2);
      expect(independent.body.feedback).toStrictEqual(
        expect.arrayContaining([
          { runId: fixture.runId, ...negative },
          { runId: second.runId, ...positive },
        ]),
      );

      const completed = await completeResponseRun(fixture.owned, second);
      expect(
        completed.events.filter((event) => {
          return event.eventType === "output.message";
        }),
      ).toMatchObject([
        { runId: fixture.runId },
        { runId: fixture.runId },
        { runId: second.runId },
        { runId: second.runId },
      ]);
      const afterOutput = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(afterOutput.body).toStrictEqual(independent.body);
      await accept(
        client().remove({ headers: authenticate(actor), params }),
        [204],
      );
      const remaining = await accept(
        client().list({ headers: authenticate(actor), params }),
        [200],
      );
      expect(remaining.body).toStrictEqual({
        feedback: [{ runId: second.runId, ...positive }],
      });
    });
  });

  it("isolates actual runs across threads, users, and organizations without changing their feedback", async () => {
    const fixture = await completedResponse();
    const { actor } = fixture.owned;
    const anotherThread = await fixture.owned.run(async () => {
      const run = await runs.createThreadRun(actor, {
        prompt: "Respond in another owned chat",
        model: "claude-fable-5-1",
      });
      return await completeResponseRun(fixture.owned, run);
    });
    const peer = await completedResponse({
      actor: bdd.user({ orgId: actor.orgId }),
    });
    const otherWorkspace = await completedResponse({
      actor: bdd.user({
        userId: actor.userId,
        orgId: `org_${randomUUID()}`,
      }),
    });
    const targets = [fixture, anotherThread, peer, otherWorkspace];
    for (const target of targets) {
      await target.owned.run(async () => {
        await accept(
          client().upsert({
            headers: authenticate(target.owned.actor),
            params: { threadId: target.threadId, runId: target.runId },
            body: positive,
          }),
          [200],
        );
      });
    }

    await fixture.owned.run(async () => {
      const params = { threadId: fixture.threadId, runId: fixture.runId };
      const negative: ChatResponseFeedbackRequest = {
        rating: "down",
        reasons: ["other"],
        comment: "An unauthorized replacement must not be saved.",
      };
      for (const viewer of [peer.owned.actor, otherWorkspace.owned.actor]) {
        await expectDenied(authenticate(viewer), params, 404, negative);
      }
      for (const target of [anotherThread, peer, otherWorkspace]) {
        for (const mismatch of [
          {
            requester: actor,
            params: { threadId: fixture.threadId, runId: target.runId },
          },
          {
            requester: target.owned.actor,
            params: { threadId: target.threadId, runId: fixture.runId },
          },
        ]) {
          await accept(
            client().upsert({
              headers: authenticate(mismatch.requester),
              params: mismatch.params,
              body: negative,
            }),
            [404],
          );
          await accept(
            client().remove({
              headers: authenticate(mismatch.requester),
              params: mismatch.params,
            }),
            [404],
          );
        }
      }
      const missingRun = { threadId: fixture.threadId, runId: randomUUID() };
      await accept(
        client().upsert({
          headers: authenticate(actor),
          params: missingRun,
          body: positive,
        }),
        [404],
      );
      await accept(
        client().remove({
          headers: authenticate(actor),
          params: missingRun,
        }),
        [404],
      );
    });

    for (const target of targets) {
      await target.owned.run(async () => {
        const current = await accept(
          client().list({
            headers: authenticate(target.owned.actor),
            params: { threadId: target.threadId },
          }),
          [200],
        );
        expect(current.body).toStrictEqual({
          feedback: [{ runId: target.runId, ...positive }],
        });
      });
    }
  });

  it("does not grant feedback access to an anonymous or signed-in public-share viewer", async () => {
    const fixture = await completedResponse();
    await fixture.owned.run(async () => {
      const { actor } = fixture.owned;
      installSharedThreadStorage(context);
      mockOptionalEnv("GCP_LLM_PROJECT_ID", undefined);
      const shares = setupApp({ context, routes: sharedThreadRoutes })(
        sharedThreadsContract,
      );
      const shared = await accept(
        shares.create({
          headers: authenticate(actor),
          params: { threadId: fixture.threadId },
          body: { eventIds: [fixture.responseEventId] },
        }),
        [201],
      );
      const snapshot = await accept(
        shares.get({ params: { id: shared.body.id } }),
        [200],
      );
      expect(snapshot.body.messages).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            role: "assistant",
            content: "A persisted assistant response.",
          }),
        ]),
      );

      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      await expectDenied(
        {},
        { threadId: fixture.threadId, runId: fixture.runId },
        401,
      );
      const viewer = bdd.user({ orgId: actor.orgId });
      await enableFeedback(viewer);
      await accept(shares.get({ params: { id: shared.body.id } }), [200]);
      await expectDenied(
        authenticate(viewer),
        { threadId: fixture.threadId, runId: fixture.runId },
        404,
      );
      await expectDenied(
        authenticate(viewer),
        { threadId: shared.body.id, runId: fixture.runId },
        404,
      );
      await accept(
        shares.delete({
          headers: authenticate(actor),
          params: { id: shared.body.id },
        }),
        [204],
      );
    });
  });

  it("rejects unsupported ratings, reasons, and excessive reason lists through the production request parser", async () => {
    const actor = bdd.user();
    await enableFeedback(actor);
    const request = setupRawAppRequest({
      context,
      routes: chatResponseFeedbackRoutes,
    });
    const headers = {
      ...authenticate(actor),
      "content-type": "application/json",
    };
    const path = `/api/chat-threads/${randomUUID()}/response-feedback/${randomUUID()}`;
    for (const body of [
      { rating: "neutral", reasons: [], comment: "" },
      { rating: "down", reasons: ["not-a-feedback-reason"], comment: "" },
      {
        rating: "down",
        reasons: [
          "other",
          "other",
          "other",
          "other",
          "other",
          "other",
          "other",
        ],
        comment: "",
      },
    ]) {
      const response = await request(path, {
        method: "PUT",
        headers,
        body: JSON.stringify(body),
      });
      expect(response.status).toBe(400);
    }
  });
});
