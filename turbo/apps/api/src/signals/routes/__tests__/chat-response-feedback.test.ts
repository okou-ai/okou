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
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { chatResponseFeedbackRoutes } from "../chat-response-feedback";
import { chatThreadRoutes } from "../chat-threads";
import { cronProjectChatEventSearchRoutes } from "../cron-project-chat-event-search";
import { cronRetainChatEventsRoutes } from "../cron-retain-chat-events";
import { cronSnapshotChatEventsRoutes } from "../cron-snapshot-chat-events";
import { sharedThreadRoutes } from "../shared-threads";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { settleIncludingAbort } from "../../utils";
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
  it("pf-329 requires the signed-in workspace, defaults external off and staff on, and honors personal overrides", async () => {
    const params = { threadId: randomUUID(), runId: randomUUID() };
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    await expectDenied({}, params, 401);

    clerk.session(`user_${randomUUID()}`, null);
    await expectDenied({ authorization: "Bearer clerk-session" }, params, 401);

    const external = bdd.user({ orgId: `org_${randomUUID()}` });
    const externalThread = await chat.createThread(external, {});
    const externalOwned = { threadId: externalThread.id, runId: params.runId };
    const externalDenied = await expectDenied(
      authenticate(external),
      externalOwned,
      403,
    );
    expect(externalDenied).toMatchObject({ error: { code: "FORBIDDEN" } });
    await enableFeedback(external);
    const externalListed = await accept(
      client().list({
        headers: authenticate(external),
        params: { threadId: externalThread.id },
      }),
      [200],
    );
    expect(externalListed.body).toStrictEqual({ feedback: [] });
    expect(externalListed.headers.get("cache-control")).toBe(
      "private, no-store",
    );
    await accept(
      client().upsert({
        headers: authenticate(external),
        params: externalOwned,
        body: positive,
      }),
      [404],
    );

    const staffOrgId = createUniqueStaffOrgIdFixture();
    const staff = bdd.user({ orgId: staffOrgId });
    const staffThread = await chat.createThread(staff, {});
    const staffOwned = { threadId: staffThread.id, runId: params.runId };
    const staffListed = await accept(
      client().list({
        headers: authenticate(staff),
        params: { threadId: staffThread.id },
      }),
      [200],
    );
    expect(staffListed.body).toStrictEqual({ feedback: [] });
    expect(staffListed.headers.get("cache-control")).toBe("private, no-store");
    await accept(
      client().upsert({
        headers: authenticate(staff),
        params: staffOwned,
        body: positive,
      }),
      [404],
    );

    await enableFeedback(staff, false);
    const staffOptedOut = await expectDenied(
      authenticate(staff),
      staffOwned,
      403,
    );
    expect(staffOptedOut).toMatchObject({ error: { code: "FORBIDDEN" } });
    await deleteFeatureSwitchesForUser(context, {
      ...staff,
      orgId: staffOrgId,
    });
    const staffRestored = await accept(
      client().list({
        headers: authenticate(staff),
        params: { threadId: staffThread.id },
      }),
      [200],
    );
    expect(staffRestored.body).toStrictEqual({ feedback: [] });
  });

  it(
    "pf-330 keeps feedback private and restores a rating after repeat-safe removal without changing the Run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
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
          expect(result.headers.get("cache-control")).toBe("private, no-store");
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

        const removed = await accept(
          client().remove({ headers: authenticate(actor), params }),
          [204],
        );
        expect(removed.headers.get("cache-control")).toBe("private, no-store");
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
        expect(
          runs.receivedDispatches(fixture.owned.runnerGroup),
        ).toStrictEqual(dispatches);
        expect((await runs.readRun(actor, fixture.runId)).status).toBe(
          "completed",
        );
      });
    },
  );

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

  it(
    "pf-332 shares one rating across a Run and keeps each Run independently editable",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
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
        const beforeOutput = await chat.listThreadEvents(
          actor,
          fixture.threadId,
        );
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
        const secondRating: ChatResponseFeedbackRequest = {
          rating: "down",
          reasons: ["formatting"],
          comment: "Only the second answer needs a clearer layout.",
        };
        await accept(
          client().upsert({
            headers: authenticate(actor),
            params: { threadId: fixture.threadId, runId: second.runId },
            body: secondRating,
          }),
          [200],
        );
        const both = await accept(
          client().list({ headers: authenticate(actor), params }),
          [200],
        );
        expect(both.body.feedback).toHaveLength(2);
        expect(both.body.feedback).toStrictEqual(
          expect.arrayContaining([
            { runId: fixture.runId, ...negative },
            { runId: second.runId, ...secondRating },
          ]),
        );

        await accept(
          client().remove({ headers: authenticate(actor), params }),
          [204],
        );
        const remaining = await accept(
          client().list({ headers: authenticate(actor), params }),
          [200],
        );
        expect(remaining.body).toStrictEqual({
          feedback: [{ runId: second.runId, ...secondRating }],
        });
      });
    },
  );

  it(
    "pf-333 keeps real Run ratings attached to their own Chat",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const first = await completedResponse();
      const { actor } = first.owned;
      await first.owned.run(async () => {
        const second = await runs.createThreadRun(actor, {
          prompt: "Review a different document in a new Chat",
          model: "claude-fable-5-1",
        });
        await first.owned.executionInput(second.runId);
        expect(second.threadId).not.toBe(first.threadId);

        const firstRating = {
          ...positive,
          comment: "Useful for the first document.",
        };
        const secondRating: ChatResponseFeedbackRequest = {
          rating: "down",
          reasons: ["incomplete"],
          comment: "The second document needs more detail.",
        };
        const pairs = [
          { threadId: first.threadId, runId: first.runId, rating: firstRating },
          {
            threadId: second.threadId,
            runId: second.runId,
            rating: secondRating,
          },
        ];
        const api = client();
        const headers = authenticate(actor);
        for (const { threadId, runId, rating } of pairs) {
          await accept(
            api.upsert({ headers, params: { threadId, runId }, body: rating }),
            [200],
          );
        }
        for (const params of [
          { threadId: first.threadId, runId: second.runId },
          { threadId: second.threadId, runId: first.runId },
          { threadId: first.threadId, runId: randomUUID() },
        ]) {
          await accept(api.upsert({ headers, params, body: positive }), [404]);
          await accept(api.remove({ headers, params }), [404]);
        }
        for (const { threadId, runId, rating } of pairs) {
          await expect(
            accept(api.list({ headers, params: { threadId } }), [200]),
          ).resolves.toMatchObject({
            body: { feedback: [{ runId, ...rating }] },
          });
        }
      });
    },
  );

  it(
    "pf-333 keeps saved Run feedback private across signed-in members and workspaces",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, threadId, runId } = await completedResponse();
      const { actor } = owned;
      const viewers = [
        bdd.user({ orgId: actor.orgId }),
        bdd.user({ userId: actor.userId, orgId: `org_${randomUUID()}` }),
      ];
      const params = { threadId, runId };
      const saved = {
        ...positive,
        comment: "Keep the existing explanation.",
      };
      await owned.run(async () => {
        await accept(
          client().upsert({
            headers: authenticate(actor),
            params,
            body: saved,
          }),
          [200],
        );
        for (const viewer of viewers) {
          const { orgId } = viewer;
          if (!orgId) {
            throw new Error("Expected a workspace for the separate viewer");
          }
          await enableFeedback(viewer);
          const denied = await settleIncludingAbort(() => {
            return expectDenied(authenticate(viewer), params, 404, {
              rating: "down",
              reasons: ["other"],
              comment: "This unrelated feedback must not replace the rating.",
            });
          });
          await deleteFeatureSwitchesForUser(context, { ...viewer, orgId });
          if (!denied.ok) {
            throw denied.error;
          }
        }
        const result = await accept(
          client().list({ headers: authenticate(actor), params: { threadId } }),
          [200],
        );
        expect(result.body).toStrictEqual({ feedback: [{ runId, ...saved }] });
      });
    },
  );

  it(
    "pf-334 shares an assistant reply without sharing its saved rating or write access",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = await completedResponse();
      await fixture.owned.run(async () => {
        const { actor } = fixture.owned;
        const params = { threadId: fixture.threadId, runId: fixture.runId };
        const confidential: ChatResponseFeedbackRequest = {
          rating: "down",
          reasons: ["incomplete"],
          comment: "Private feedback about the shared answer.",
        };
        await accept(
          client().upsert({
            headers: authenticate(actor),
            params,
            body: confidential,
          }),
          [200],
        );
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

        expect(JSON.stringify(snapshot.body)).not.toContain(
          confidential.comment,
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
        const restored = await accept(
          client().list({
            headers: authenticate(actor),
            params,
          }),
          [200],
        );
        expect(restored.body).toStrictEqual({
          feedback: [{ runId: fixture.runId, ...confidential }],
        });
        await accept(
          shares.delete({
            headers: authenticate(actor),
            params: { id: shared.body.id },
          }),
          [204],
        );
      });
    },
  );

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
