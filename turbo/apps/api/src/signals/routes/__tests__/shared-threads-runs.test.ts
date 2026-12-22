import { randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";

import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import {
  chatThreadByIdContract,
  chatThreadEventsContract,
  chatThreadsContract,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { runnerDispatchEnvelopeSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import { runnersHeartbeatContract } from "@okouai/api-contracts/contracts/runners";
import {
  sharedThreadVisibilityContract,
  type SharedThreadCard,
} from "@okouai/api-contracts/contracts/shared-thread-visibility";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import {
  webhookCompleteContract,
  webhookStripeContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { mockStripeClient } from "../../external/stripe-client";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactDownloadRoutes } from "../artifact-downloads";
import { artifactReferenceRoutes } from "../artifact-references";
import { chatEventsRoutes } from "../chat-events";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { chatThreadDeleteRoutes } from "../chat-threads-delete";
import { runnersRoutes } from "../runners";
import { sharedThreadRoutes } from "../shared-threads";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksStripeRoutes } from "../webhooks-stripe";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { projectChatEventRows } from "./helpers/chat-event-test-reader";
import { mockClerkUsers } from "./helpers/clerk-users";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const bdd = createBddApi(context);
const chatCallbacks = createChatCallbacksApi(context);

const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...sharedThreadRoutes,
    ...artifactCatalogRoutes,
    ...artifactReferenceRoutes,
    ...artifactDownloadRoutes,
    ...uploadsPrepareRoutes,
    ...uploadsCompleteRoutes,
    ...chatEventsRoutes,
    ...chatThreadCreateRoutes,
    ...chatThreadDeleteRoutes,
    ...chatThreadRoutes,
    ...webhooksAgentCompleteRoutes,
    ...webhooksStripeRoutes,
    ...runnersRoutes,
  ],
});
const shares = app(sharedThreadsContract);
const visibility = app(sharedThreadVisibilityContract);
const catalog = app(artifactCatalogContract);
const artifactRefs = app(artifactReferencesContract);
const artifactDownloads = app(artifactDownloadsContract);
const uploads = app(uploadsContract);
const chatEvents = app(chatEventsContract);
const chatThreads = app(chatThreadsContract);
const chatThreadById = app(chatThreadByIdContract);
const threadEvents = app(chatThreadEventsContract);
const agentComplete = app(webhookCompleteContract);
const stripeWebhook = app(webhookStripeContract);
const runnersHeartbeat = app(runnersHeartbeatContract);

function signIn(user: ApiTestUser | null) {
  if (!user) {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    return {};
  }
  createRouteMocks(context).clerk.session(
    user.userId,
    user.orgId,
    user.orgRole ?? (user.orgId ? "org:admin" : undefined),
  );
  return headers;
}

function requireOrgId(user: ApiTestUser): string {
  if (!user.orgId) {
    throw new Error("Expected member to belong to an organization");
  }
  return user.orgId;
}

function buildProStripeFixture(actor: ApiTestUser, priceId: string) {
  const orgId = requireOrgId(actor);
  const suffix = randomUUID();
  const customerId = `cus_pro_${suffix}`;
  const subscriptionId = `sub_pro_${suffix}`;
  const invoiceId = `in_pro_${suffix}`;
  const periodEndUnix = Math.floor(now() / 1000) + 30 * 86_400;
  const customer = {
    id: customerId,
    object: "customer",
    metadata: { orgId },
  };
  const subscription = {
    id: subscriptionId,
    object: "subscription",
    status: "active",
    customer: customerId,
    cancel_at_period_end: false,
    cancel_at: null,
    schedule: null,
    trial_end: null,
    metadata: {},
    items: {
      object: "list",
      has_more: false,
      url: `/v1/subscription_items?subscription=${subscriptionId}`,
      data: [
        {
          id: `si_pro_${suffix}`,
          object: "subscription_item",
          price: { id: priceId, object: "price" },
          current_period_start: periodEndUnix - 30 * 86_400,
          current_period_end: periodEndUnix,
        },
      ],
    },
  };
  const invoicePaidEvent = {
    id: `evt_pro_${suffix}`,
    object: "event",
    created: Math.floor(now() / 1000),
    type: "invoice.paid",
    data: {
      object: {
        id: invoiceId,
        object: "invoice",
        customer: customerId,
        metadata: {},
        parent: { subscription_details: { subscription: subscriptionId } },
        lines: {
          has_more: false,
          data: [
            {
              price: { id: priceId },
              parent: { type: "subscription_item_details" },
              period: {
                start: periodEndUnix - 30 * 86_400,
                end: periodEndUnix,
              },
            },
          ],
        },
      },
    },
  };
  const signature = `t=1,v1=${suffix}`;
  return { customer, subscription, invoicePaidEvent, signature };
}

async function grantProMembers(actors: readonly ApiTestUser[]): Promise<void> {
  mockOptionalEnv("STRIPE_WEBHOOK_SECRET", "whsec_bdd_stripe");
  const priceId = env("OKOU_PRICE_PRO")?.[0];
  if (!priceId) {
    throw new Error("Expected a configured pro subscription price");
  }
  const fixtures = actors.map((actor) => {
    return buildProStripeFixture(actor, priceId);
  });
  const customersById = new Map(
    fixtures.map((fixture) => {
      return [fixture.customer.id, fixture.customer] as const;
    }),
  );
  const subscriptionsById = new Map(
    fixtures.map((fixture) => {
      return [fixture.subscription.id, fixture.subscription] as const;
    }),
  );
  const eventsBySignature = new Map(
    fixtures.map((fixture) => {
      return [fixture.signature, fixture.invoicePaidEvent] as const;
    }),
  );
  mockStripeClient(context.mocks.stripe);
  context.mocks.stripe.customers.retrieve.mockImplementation((id: unknown) => {
    return Promise.resolve(
      typeof id === "string" ? customersById.get(id) : undefined,
    );
  });
  context.mocks.stripe.subscriptions.retrieve.mockImplementation(
    (id: unknown) => {
      return Promise.resolve(
        typeof id === "string" ? subscriptionsById.get(id) : undefined,
      );
    },
  );
  context.mocks.stripe.webhooks.constructEventAsync.mockImplementation(
    (_payload: unknown, signature: unknown) => {
      return Promise.resolve(
        typeof signature === "string"
          ? eventsBySignature.get(signature)
          : undefined,
      );
    },
  );
  await Promise.all(
    fixtures.map((fixture) => {
      return accept(
        stripeWebhook.post({
          body: JSON.stringify(fixture.invoicePaidEvent),
          extraHeaders: { "stripe-signature": fixture.signature },
        }),
        [200],
      );
    }),
  );
}

interface DispatchedRunInfo {
  readonly sandboxToken: string;
  readonly cliAgentType: string;
}

async function registerDirectRunnerForTest() {
  const group = `vm0/bdd-${randomUUID().slice(0, 8)}`;
  const runnerId = randomUUID();
  const hostname = `runner-${runnerId}.okou.app`;
  const authorization = `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`;
  const dispatchedRuns = new Map<string, DispatchedRunInfo>();
  mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
  server.use(
    http.post(
      `https://${hostname}/runners/${runnerId}/control/runs/:runId/dispatch`,
      async ({ request }) => {
        if (request.headers.get("authorization") !== authorization) {
          return new HttpResponse(null, { status: 401 });
        }
        const encoding = request.headers.get("content-encoding");
        const bytes =
          encoding === "gzip"
            ? gunzipSync(Buffer.from(await request.arrayBuffer())).toString(
                "utf8",
              )
            : await request.text();
        const envelope = runnerDispatchEnvelopeSchema.parse(JSON.parse(bytes));
        dispatchedRuns.set(envelope.executionContext.runId, {
          sandboxToken: envelope.executionContext.sandboxToken,
          cliAgentType: envelope.executionContext.cliAgentType,
        });
        return HttpResponse.json({
          runnerId,
          heartbeatGeneration: 1,
          runId: envelope.executionContext.runId,
          disposition: "accepted",
        });
      },
    ),
  );
  await accept(
    runnersHeartbeat.heartbeat({
      headers: { authorization },
      body: {
        runnerId,
        runnerHostname: hostname,
        group,
        snapshotGeneration: 1,
        snapshotSequence: 1,
        totalVcpu: 8,
        totalMemoryMb: 16_384,
        maxConcurrent: 2,
        allocatedVcpu: 0,
        allocatedMemoryMb: 0,
        runningCount: 0,
        admittableProfiles: ["vm0/default"],
        heldSandboxStates: [],
        heldHomeStates: [],
        activeReuseProducers: [],
        mode: "running",
        ingressServiceActive: true,
      },
    }),
    [200],
  );
  return { dispatchedRuns };
}

interface TrackedRun extends DispatchedRunInfo {
  readonly threadId: string;
}

interface ActiveRunTracker {
  readonly dispatchedRuns: ReadonlyMap<string, DispatchedRunInfo>;
  readonly track: (runId: string, run: TrackedRun) => void;
  readonly deleteThreadOnCleanup: (threadId: string) => void;
}

async function setupProRunMember(options?: {
  readonly extraProMember?: ApiTestUser;
}) {
  const member = bdd.user();
  const orgId = requireOrgId(member);
  chatCallbacks.acceptChatObjectStorage();
  installSharedThreadStorage(context);
  context.mocks.axiom.ingest.mockResolvedValue(true);
  chatCallbacks.disableVapid();

  const members: readonly ApiTestUser[] = options?.extraProMember
    ? [member, options.extraProMember]
    : [member];

  mockClerkUsers(
    context,
    members.map((actor) => {
      return {
        id: actor.userId,
        emailAddresses: [
          { id: `email_${actor.userId}`, emailAddress: actor.email },
        ],
        primaryEmailAddressId: `email_${actor.userId}`,
        firstName: "BDD",
        lastName: "User",
      };
    }),
  );

  const seedMemberships = async () => {
    const membershipStore = createStore();
    await membershipStore.set(
      seedOrgMembership$,
      {
        orgId,
        userId: member.userId,
        role: "admin",
        name: "Origin Workspace",
      },
      context.signal,
    );
    if (options?.extraProMember) {
      await membershipStore.set(
        seedOrgMembership$,
        {
          orgId: requireOrgId(options.extraProMember),
          userId: options.extraProMember.userId,
          role: "admin",
          name: "Other Workspace",
        },
        context.signal,
      );
    }
  };

  const [runner] = await Promise.all([
    registerDirectRunnerForTest(),
    seedMemberships(),
    grantProMembers(members),
  ]);

  const activeRuns = new Map<string, TrackedRun>();
  const threadsToDelete = new Set<string>();

  onTestFinished(async () => {
    context.mocks.ably.publish.mockResolvedValue(undefined);
    if (threadsToDelete.size > 0) {
      const cleanupHeaders = signIn(member);
      await Promise.all(
        [...threadsToDelete].map((threadId) => {
          return accept(
            chatThreadById.delete({
              headers: cleanupHeaders,
              params: { id: threadId },
            }),
            [204],
          );
        }),
      );
    }
    const runsToComplete = [...activeRuns].filter(([, run]) => {
      return !threadsToDelete.has(run.threadId);
    });
    if (runsToComplete.length > 0) {
      await Promise.all(
        runsToComplete.map(([runId, run]) => {
          return accept(
            agentComplete.complete({
              headers: { authorization: `Bearer ${run.sandboxToken}` },
              body: {
                runId,
                exitCode: 0,
                completion: {},
              },
            }),
            [200],
          );
        }),
      );
    }
    await flushWaitUntilForTest();
  });

  const tracker: ActiveRunTracker = {
    dispatchedRuns: runner.dispatchedRuns,
    track(runId: string, run: TrackedRun) {
      activeRuns.set(runId, run);
    },
    deleteThreadOnCleanup(threadId: string) {
      threadsToDelete.add(threadId);
    },
  };

  return { member, orgId, tracker };
}

async function uploadStoredFile(
  actor: ApiTestUser,
  file: {
    readonly filename: string;
    readonly contentType: string;
    readonly bytes: Buffer;
    readonly visibility: "private" | "public";
  },
) {
  const uploader: ApiTestUser =
    file.visibility === "public"
      ? { ...actor, orgId: null, orgRole: undefined }
      : actor;
  const prepared = await accept(
    uploads.prepare({
      headers: signIn(uploader),
      body: {
        filename: file.filename,
        contentType: file.contentType,
        size: file.bytes.byteLength,
      },
    }),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected a single-PUT upload URL");
  }
  const uploadUrl = prepared.body.uploadUrl;
  const putResponse = await fetch(uploadUrl, {
    method: "PUT",
    headers: {
      "Content-Type": file.contentType,
      ...prepared.body.uploadHeaders,
    },
    body: new Uint8Array(file.bytes),
  });
  expect(putResponse.status).toBe(200);
  const completed = await accept(
    uploads.complete({
      headers: signIn(uploader),
      body: { id: prepared.body.id },
    }),
    [200],
  );
  return completed.body;
}

async function sendPromptAndWaitForRun(
  member: ApiTestUser,
  tracker: ActiveRunTracker,
  args: {
    readonly threadId?: string;
    readonly prompt: string;
    readonly userMessage: UserMessageInputDocument;
    readonly hasTextContent?: boolean;
    readonly sourceRunId?: string;
    readonly readEventId?: boolean;
  },
) {
  const seenRunIds = new Set(tracker.dispatchedRuns.keys());
  const clientEventId = randomUUID();
  const sent = await accept(
    chatEvents.send({
      headers: signIn(member),
      body: {
        prompt: args.prompt,
        hasTextContent: args.hasTextContent ?? true,
        clientEventId,
        model: null,
        userMessage: args.userMessage,
        ...(args.threadId === undefined ? {} : { threadId: args.threadId }),
        ...(args.sourceRunId === undefined
          ? {}
          : { sourceRunId: args.sourceRunId }),
      },
    }),
    [201],
  );
  await flushWaitUntilForTest();
  if (args.readEventId === false) {
    const newEntry = [...tracker.dispatchedRuns.entries()].find(([runId]) => {
      return !seenRunIds.has(runId);
    });
    if (!newEntry) {
      throw new Error("Expected the Thread send to dispatch a new Run");
    }
    const [runId, dispatched] = newEntry;
    tracker.track(runId, {
      ...dispatched,
      threadId: sent.body.threadId,
    });
    return {
      threadId: sent.body.threadId,
      runId,
      eventId: clientEventId,
    };
  }
  const listed = await accept(
    threadEvents.rows({
      headers: signIn(member),
      params: { threadId: sent.body.threadId },
      query: { sinceSeqId: 0, limit: 50 },
    }),
    [200],
  );
  const events = projectChatEventRows(listed.body.rows);
  const claimed = events.find((event) => {
    return (
      event.eventType === "input.prompt" &&
      event.revokesEventId === clientEventId &&
      event.runId !== undefined
    );
  });
  if (!claimed || !claimed.runId) {
    throw new Error("Expected the Thread send to launch a Run");
  }
  const dispatched = tracker.dispatchedRuns.get(claimed.runId);
  if (!dispatched) {
    throw new Error("Expected the Run to be directly dispatched to the Runner");
  }
  tracker.track(claimed.runId, {
    ...dispatched,
    threadId: sent.body.threadId,
  });
  return {
    threadId: sent.body.threadId,
    runId: claimed.runId,
    eventId: claimed.id,
  };
}

function titleModel(text: string) {
  const requests: ReturnType<typeof openRouterTextRequest>[] = [];
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      requests.push(openRouterTextRequest(await request.json()));
      return openRouterTextResponse(text);
    }),
  );
  return requests;
}

function referenceFromArtifactUrl(url: string): {
  readonly parsed: URL;
  readonly reference: string;
} {
  const parsed = new URL(url);
  expect(parsed.pathname.startsWith("/artifacts/")).toBeTruthy();
  return {
    parsed,
    reference: parsed.pathname.slice("/artifacts/".length),
  };
}

async function sharedCatalogEntries(member: ApiTestUser, threadId: string) {
  const listed = await accept(
    catalog.list({
      headers: signIn(member),
      query: { kind: "shared-thread", chatThreadId: threadId },
    }),
    [200],
  );
  return listed.body.artifacts;
}

async function turnWithDelayedConfirmation(
  answer = "The monthly plan costs less",
) {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const { runId, threadId } = await owner.sendChatRun(actor, {
    prompt: "Compare the plans",
  });
  const { sandboxToken } = await owner.executionInput(runId);
  const runner = { authorization: `Bearer ${sandboxToken}` };
  const runs = createRunsApi(context);
  const callbacks = createWebhookCallbackApi(context);

  async function submit(prompt: string) {
    const clientEventId = randomUUID();
    await owner.sendWaitingChatInput(actor, {
      threadId,
      clientEventId,
      prompt,
    });
    return clientEventId;
  }

  async function reply(text: string, sequenceNumber: number) {
    await callbacks.requestAgentEvents(
      {
        runId,
        events: [
          {
            type: "assistant",
            sequenceNumber,
            message: { content: [{ type: "text", text }] },
          },
        ],
      },
      runner,
      [200],
    );
  }

  const early = await submit("Include the cost");
  await reply(answer, 0);
  await runs.declareSteeredInput(sandboxToken, runId, early);
  const late = await submit("What about support?");
  await runs.declareSteeredInput(sandboxToken, runId, late);

  const listed = await accept(
    threadEvents.rows({
      headers: signIn(actor),
      params: { threadId },
      query: { sinceSeqId: 0 },
    }),
    [200],
  );
  // Include the revoked submission and send the selection out of order.
  const ids = listed.body.rows
    .flatMap((row) => {
      return row.runId === runId || row.id === early ? [row.id] : [];
    })
    .reverse();

  return {
    ids,
    actor,
    threadId,
    replyId: listed.body.rows.find((row) => {
      return row.eventType === "output.message";
    })?.id,
    async finish(laterAnswer?: string) {
      if (laterAnswer) {
        await reply(laterAnswer, 1);
      }
      await callbacks.requestAgentComplete(
        {
          runId,
          exitCode: 0,
          lastEventSequence: laterAnswer ? 1 : 0,
          completion: {},
        },
        runner,
        [200],
      );
      await flushWaitUntilForTest();
    },
    async share(eventIds = ids) {
      const created = await accept(
        shares.create({
          headers: signIn(actor),
          params: { threadId },
          body: { eventIds },
        }),
        [201],
      );
      const read = await accept(
        shares.get({ headers: signIn(null), params: { id: created.body.id } }),
        [200],
      );
      return read.body.messages;
    },
  };
}

const card = [
  "```okou-options",
  JSON.stringify({
    title: "Plan",
    options: [
      {
        id: "one",
        label: "Brief",
        preview: "First **preview**\nwraps  \nhere\n\n- Review\n  - draft",
      },
      {
        id: "two",
        label: "Long",
        preview:
          "[Hidden detail](/chats/private) for {{name}} ![Chart](https://example.org/private.png) [Report](relative.pdf) `{{code}}`",
      },
    ],
    actions: [{ type: "confirm", label: "Use it" }],
  }),
  "```",
].join("\n");

test("refuses ambiguous Options cards before publication even with matching counts", async () => {
  // CommonMark sees only the first card and marked sees only the second.
  const turn = await turnWithDelayedConfirmation(
    ["<project_name>", card, "", "<preview>", card].join("\n"),
  );
  await turn.finish();
  installSharedThreadStorage(context);
  const { actor, threadId, replyId } = turn;
  if (!replyId) {
    throw new Error("Missing assistant reply");
  }
  const requests = titleModel("Plan");
  const params = { threadId };
  const headers = signIn(actor);
  await accept(
    shares.create({ headers, params, body: { eventIds: [replyId] } }),
    [400],
  );
  await accept(
    visibility.create({
      headers,
      params,
      body: { audience: "public", eventIds: [replyId] },
    }),
    [400],
  );
  for (const choice of [
    { startLine: 1, optionId: "two" },
    { startLine: 6, optionId: null },
  ]) {
    await accept(
      visibility.create({
        headers,
        params,
        body: {
          audience: "public",
          events: [{ id: replyId, cards: [choice] }],
        },
      }),
      [400],
    );
  }
  expect(requests).toHaveLength(0);
});

test("distinguishes a real Options card after HTML from literal code examples", async () => {
  // The first outer marker belongs to HTML. The blank line ends that block.
  const before = "<preview>\r\n````markdown\r\n\r\n";
  const examples = [
    "List",
    "- Example",
    ...card.split("\n").map((line) => {
      return "  " + line;
    }),
    "",
    ...card.split("\n").map((line) => {
      return "> " + line;
    }),
  ].join("\r\n");
  const source = before + card.replaceAll("\n", "\r\n") + "\r\n" + examples;
  const turn = await turnWithDelayedConfirmation(source);
  await turn.finish();
  installSharedThreadStorage(context);
  titleModel("Examples");
  if (!turn.replyId) {
    throw new Error("Missing assistant reply");
  }
  const messages = await turn.share([turn.replyId]);
  expect(messages).toStrictEqual([
    {
      role: "assistant",
      messageIndex: 0,
      runIndex: 0,
      content: before + examples,
    },
  ]);
});

test("publishes only the choices in the Android Options share preview", async () => {
  const example =
    "Example\n\n````markdown\n" +
    card.replaceAll("Hidden detail", "Literal example") +
    "\n````\n\n```okou-options\n{}\n```";
  // Android treats a standalone break as a paragraph, so the next fence is a card.
  const intro = "Choose\n\n<br />";
  // CommonMark allows trailing tabs on closing fences and decodes the info string.
  const source = [
    intro,
    card + "\t",
    "Then",
    card.replaceAll("okou-options", "okou-options&#32;"),
    example,
  ].join("\n");
  const turn = await turnWithDelayedConfirmation(source);
  await turn.finish();
  installSharedThreadStorage(context);
  const { actor, threadId, replyId } = turn;
  if (!replyId) {
    throw new Error("Missing assistant reply");
  }
  const requests = titleModel("Plan");
  const params = { threadId };
  const create = (...cards: SharedThreadCard[]) => {
    return visibility.create({
      headers: signIn(actor),
      params,
      body: { audience: "public", events: [{ id: replyId, cards }] },
    });
  };
  async function checkSnapshot(id: string, lines: string[]) {
    const content = [...lines, example].join("\n");
    const read = await accept(
      shares.get({ headers: signIn(null), params: { id } }),
      [200],
    );
    expect(read.body.messages).toStrictEqual([
      { role: "assistant", messageIndex: 0, runIndex: 0, content },
    ]);
    expect(requests.at(-1)?.messages.at(-1)?.content).toContain(
      "assistant: " + [...lines, "Example"].join("\n"),
    );
  }
  const first = "Plan\nBrief\nFirst preview wraps\nhere\n\nReview draft";
  const second = "Plan\nLong\nHidden detail for name Chart Report {{code}}";
  const a = { startLine: 3, optionId: "one" };
  const b = { startLine: 7, optionId: "two" };
  const both = await accept(create(a, b), [201]);
  await checkSnapshot(both.body.id, [intro, first, "Then", second]);
  const one = await accept(
    create({ ...a, optionId: "two" }, { ...b, optionId: null }),
    [201],
  );
  await checkSnapshot(one.body.id, [intro, second, "Then"]);
  await accept(create({ ...a, optionId: "missing" }, b), [400]);
  await accept(create(a), [400]);
  await accept(create(a, a), [400]);
  await accept(create(a, { ...b, startLine: 8 }), [400]);
  await accept(create(a, b, { startLine: 13, optionId: null }), [400]);
  const legacy = await accept(
    shares.create({
      headers: signIn(actor),
      params,
      body: { eventIds: [replyId] },
    }),
    [201],
  );
  await checkSnapshot(legacy.body.id, [intro, "Then"]);
  const original = await accept(
    threadEvents.rows({
      headers: signIn(actor),
      params,
      query: { sinceSeqId: 0 },
    }),
    [200],
  );
  expect(
    original.body.rows.find((row) => {
      return row.id === replyId;
    })?.payload?.content,
  ).toBe(source);
});

test("only moves the completed reply past prompts submitted before it", async () => {
  const turn = await turnWithDelayedConfirmation();
  titleModel("Monthly plans");
  const active = await turn.share();
  expect(
    active.map((message) => {
      return message.content;
    }),
  ).toStrictEqual([
    "Compare the plans",
    "The monthly plan costs less",
    "Include the cost",
    "What about support?",
  ]);
  await turn.finish();
  const completed = await turn.share();
  expect(completed).toStrictEqual([
    {
      messageIndex: 0,
      runIndex: 0,
      role: "user",
      content: "Compare the plans",
    },
    { messageIndex: 1, runIndex: 0, role: "user", content: "Include the cost" },
    {
      messageIndex: 2,
      runIndex: 0,
      role: "assistant",
      content: "The monthly plan costs less",
    },
    {
      messageIndex: 3,
      runIndex: 0,
      role: "user",
      content: "What about support?",
    },
  ]);
  // A missing ID forces the snapshot and tail reader. Each requested
  // UUID must resolve once, including repeated and uppercase selections.
  const upper = turn.ids.map((id) => {
    return id.toUpperCase();
  });
  await expect(
    turn.share([...upper, ...upper, randomUUID()]),
  ).resolves.toStrictEqual(completed);
});

test("a later private answer keeps an earlier shared response in place", async () => {
  const turn = await turnWithDelayedConfirmation();
  await turn.finish("Private negotiated rates");
  const requests = titleModel("Monthly plans");
  const messages = await turn.share();
  expect(
    messages.map((message) => {
      return message.content;
    }),
  ).toStrictEqual([
    "Compare the plans",
    "The monthly plan costs less",
    "Include the cost",
    "What about support?",
  ]);
  expect(requests.at(-1)?.messages.at(-1)?.content).toBe(
    "user: Compare the plans\nassistant: The monthly plan costs less\nuser: Include the cost\nuser: What about support?",
  );
});

describe("optional shared-thread titles", () => {
  it(
    "shared-threads-006 removes forwarded chat and quoted source identities from the public snapshot",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, tracker } = await setupProRunMember();
      const sourceThreadTitle = "Private Executive Debrief";
      const sourceThread = await accept(
        chatThreads.create({
          headers: signIn(member),
          body: { title: sourceThreadTitle, model: null },
        }),
        [201],
      );
      const sourceRun = await sendPromptAndWaitForRun(member, tracker, {
        threadId: sourceThread.body.id,
        prompt: "Prepare the executive launch brief",
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: "Prepare the executive launch brief" }],
        },
        readEventId: false,
      });

      const mailId = `mail-${randomUUID()}`;
      const sentId = `sent-${randomUUID()}`;
      const fileId = randomUUID();
      const artifactId = randomUUID();
      const mailQuote = "We confirmed Friday sign-off with leadership.";
      const artifactQuote = "Release checklist freezes Thursday at noon.";
      const noteText = "Keep the deadline";

      const forwarded = await sendPromptAndWaitForRun(member, tracker, {
        sourceRunId: sourceRun.runId,
        prompt: "Forward quoted launch details",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: mailQuote,
              note: [],
              source: {
                type: "mail",
                id: mailId,
                status: "sent",
                sentId,
              },
            },
            {
              type: "feedback",
              quote: artifactQuote,
              note: [{ type: "text", text: noteText }],
              source: {
                type: "artifact",
                fileId,
                filenameSnapshot: "launch-plan.md",
                artifactId,
              },
            },
          ],
        },
      });

      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: forwarded.threadId },
          body: { eventIds: [forwarded.eventId] },
        }),
        [201],
      );
      const shareRead = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: created.body.id },
        }),
        [200],
      );

      expect(shareRead.body.messages).toStrictEqual([
        {
          messageIndex: 0,
          role: "user",
          runIndex: 0,
          content: [
            "The user quoted 2 parts of your reply:",
            "",
            `> ${mailQuote}`,
            "",
            "---",
            "",
            `> ${artifactQuote}`,
            "",
            noteText,
          ].join("\n"),
        },
      ]);

      const serializedSnapshot = JSON.stringify(shareRead.body);
      for (const forbidden of [
        sourceThreadTitle,
        sourceRun.runId,
        sourceThread.body.id,
        mailId,
        sentId,
        fileId,
        artifactId,
        "launch-plan.md",
      ]) {
        expect(serializedSnapshot).not.toContain(forbidden);
      }
    },
  );

  it(
    "shared-threads-001 creates one private-content-safe snapshot with healthy title",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, tracker } = await setupProRunMember();
      const privateTitle = "Confidential Compensation Review";
      const selectedContent = "Publish the agreed launch checklist";
      const unselectedPrivateMessage = "Private board salary adjustment 984120";

      const thread = await accept(
        chatThreads.create({
          headers: signIn(member),
          body: { title: privateTitle, model: null },
        }),
        [201],
      );
      tracker.deleteThreadOnCleanup(thread.body.id);

      const launched = await sendPromptAndWaitForRun(member, tracker, {
        threadId: thread.body.id,
        prompt: selectedContent,
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: selectedContent }],
        },
      });

      await accept(
        chatEvents.send({
          headers: signIn(member),
          body: {
            threadId: thread.body.id,
            prompt: unselectedPrivateMessage,
            hasTextContent: true,
            clientEventId: randomUUID(),
            userMessage: {
              version: 1,
              parts: [{ type: "text", text: unselectedPrivateMessage }],
            },
          },
        }),
        [201],
      );

      const rawProviderTitle = "**Launch checklist**";
      const titleRequests = titleModel(rawProviderTitle);

      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: thread.body.id },
          body: { eventIds: [launched.eventId, launched.eventId] },
        }),
        [201],
      );
      expect(Object.keys(created.body)).toStrictEqual(["id"]);
      const shareId = created.body.id;

      const anonymousHeaders = signIn(null);
      const [shareRead, metaRead] = await Promise.all([
        accept(
          shares.get({ headers: anonymousHeaders, params: { id: shareId } }),
          [200],
        ),
        accept(shares.meta({ params: { id: shareId } }), [200]),
      ]);
      const catalogEntries = await sharedCatalogEntries(member, thread.body.id);

      expect(shareRead.headers.get("cache-control")).toBe("no-store");
      expect(shareRead.body).toStrictEqual({
        id: shareId,
        title: "Launch checklist",
        messages: [
          {
            messageIndex: 0,
            role: "user",
            content: selectedContent,
            runIndex: 0,
          },
        ],
      });
      expect(metaRead.headers.get("cache-control")).toBe("no-store");
      expect(metaRead.body).toStrictEqual({ title: "Launch checklist" });
      expect(catalogEntries).toStrictEqual([
        expect.objectContaining({
          kind: "shared-thread",
          sharedThreadId: shareId,
          title: "Launch checklist",
        }),
      ]);

      const catalogEntryId = catalogEntries[0]?.id;
      if (!catalogEntryId) {
        throw new Error("Expected a shared-thread catalog artifact");
      }
      const catalogDetail = await accept(
        catalog.get({
          headers: signIn(member),
          params: { artifactId: catalogEntryId },
          query: {},
        }),
        [200],
      );
      expect(catalogDetail.body).toMatchObject({
        kind: "shared-thread",
        sharedThreadId: shareId,
        sharedThread: { id: shareId },
        title: "Launch checklist",
      });

      const publicOutputs = JSON.stringify([
        shareRead.body,
        metaRead.body,
        catalogEntries,
        catalogDetail.body,
      ]);
      expect(publicOutputs).not.toContain(privateTitle);
      expect(publicOutputs).not.toContain(unselectedPrivateMessage);
      expect(publicOutputs).not.toContain(rawProviderTitle);

      expect(titleRequests).toHaveLength(1);
      const titleRequest = titleRequests[0];
      expect(titleRequest?.model).toBe("google/gemini-3.1-flash-lite");
      expect(titleRequest?.max_tokens).toBe(2048);
      expect(titleRequest?.reasoning.effort).toBe("minimal");
      const serializedTitlePrompt = JSON.stringify(titleRequest?.messages);
      expect(serializedTitlePrompt).toContain(selectedContent);
      expect(serializedTitlePrompt).not.toContain(privateTitle);
      expect(serializedTitlePrompt).not.toContain(unselectedPrivateMessage);
    },
  );

  it(
    "shared-threads-012 rejects oversized selections before title generation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, tracker } = await setupProRunMember();
      const launched = await sendPromptAndWaitForRun(member, tracker, {
        prompt: "Hold thread active",
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: "Hold thread active" }],
        },
        readEventId: false,
      });
      tracker.deleteThreadOnCleanup(launched.threadId);

      const oversizedEventId = randomUUID();
      // 700,000 em-dashes encode to 2,100,000 UTF-8 bytes (> 2 MiB) without triggering bigram indexing.
      const twoMiBText = "\u2014".repeat(700_000);
      await accept(
        chatEvents.send({
          headers: signIn(member),
          body: {
            threadId: launched.threadId,
            prompt: "oversized",
            hasTextContent: true,
            clientEventId: oversizedEventId,
            userMessage: {
              version: 1,
              parts: [{ type: "text", text: twoMiBText }],
            },
          },
        }),
        [201],
      );

      const titleRequests = titleModel("Should never be called");
      const rejected = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: launched.threadId },
          body: { eventIds: [oversizedEventId] },
        }),
        [413],
      );

      expect(rejected.body.error.code).toBe("SHARED_THREAD_TOO_LARGE");
      expect(titleRequests).toStrictEqual([]);
      await expect(
        sharedCatalogEntries(member, launched.threadId),
      ).resolves.toStrictEqual([]);
    },
  );
});

describe("shared-thread attachments", () => {
  it(
    "shared-thread-attachments-005 publishes the annotated image without exposing its original",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("APP_URL", "https://app.okou.ai");
      const { member, tracker } = await setupProRunMember();
      const originalBytes = Buffer.from("original unredacted image");
      const annotatedBytes = Buffer.from("annotated image");
      const [original, annotated] = await Promise.all([
        uploadStoredFile(member, {
          filename: "screen.png",
          contentType: "image/png",
          bytes: originalBytes,
          visibility: "private",
        }),
        uploadStoredFile(member, {
          filename: "screen.annotated.png",
          contentType: "image/png",
          bytes: annotatedBytes,
          visibility: "private",
        }),
      ]);

      const launched = await sendPromptAndWaitForRun(member, tracker, {
        prompt: "Review the redacted screenshot",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId: original.id,
              filenameSnapshot: "screen.png",
              contentType: "image/png",
              annotatedFileId: annotated.id,
              annotations: {
                marks: [
                  {
                    id: "redact-1",
                    shape: "redact",
                    rect: { x: 0.1, y: 0.2, width: 0.3, height: 0.2 },
                  },
                ],
              },
            },
            { type: "text", text: "Review the redacted screenshot" },
          ],
        },
      });

      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: launched.threadId },
          body: { eventIds: [launched.eventId] },
        }),
        [201],
      );
      const shareRead = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: created.body.id },
        }),
        [200],
      );

      expect(shareRead.body.messages).toHaveLength(1);
      expect(JSON.stringify(shareRead.body)).not.toContain(original.id);
      const attachments = shareRead.body.messages[0]?.attachments;
      expect(attachments).toHaveLength(1);
      const attachment = attachments?.[0];
      if (!attachment) {
        throw new Error("Expected one shared attachment");
      }
      expect(attachment).toMatchObject({
        filename: "screen.annotated.png",
        contentType: "image/png",
        size: annotatedBytes.byteLength,
      });

      const { parsed, reference } = referenceFromArtifactUrl(attachment.url);
      expect(parsed.origin).toBe("https://app.okou.ai");
      expect(reference).toMatch(/^[a-z0-9]{10}\.png$/u);

      const resolved = await accept(
        artifactRefs.publicUrl({ params: { reference } }),
        [200],
      );
      const bytesResponse = await fetch(resolved.body.url);
      expect(bytesResponse.status).toBe(200);
      await expect(bytesResponse.text()).resolves.toBe("annotated image");
    },
  );

  it(
    "shared-thread-attachments-008 protects copies of private attachments across visibility changes",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("APP_URL", "https://app.okou.ai");
      const stranger = bdd.user();
      const { member, tracker } = await setupProRunMember({
        extraProMember: stranger,
      });
      const confidentialBytes = Buffer.from("confidential attachment bytes");
      const uploaded = await uploadStoredFile(member, {
        filename: "confidential.pdf",
        contentType: "application/pdf",
        bytes: confidentialBytes,
        visibility: "private",
      });

      const launched = await sendPromptAndWaitForRun(member, tracker, {
        prompt: "Review the confidential PDF",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId: uploaded.id,
              filenameSnapshot: "confidential.pdf",
              contentType: "application/pdf",
            },
            { type: "text", text: "Review the confidential PDF" },
          ],
        },
      });

      const ownerHeaders = signIn(member);
      const created = await accept(
        visibility.create({
          headers: ownerHeaders,
          params: { threadId: launched.threadId },
          body: { eventIds: [launched.eventId], audience: "private" },
        }),
        [201],
      );
      const shareId = created.body.id;

      const [ownerShare, initialVisibility] = await Promise.all([
        accept(
          shares.get({ headers: ownerHeaders, params: { id: shareId } }),
          [200],
        ),
        accept(
          visibility.get({ headers: ownerHeaders, params: { id: shareId } }),
          [200],
        ),
      ]);
      const attachmentUrl = ownerShare.body.messages[0]?.attachments?.[0]?.url;
      if (!attachmentUrl) {
        throw new Error("Expected the shared attachment URL");
      }
      const { reference } = referenceFromArtifactUrl(attachmentUrl);

      const [, ownerResolve, ownerDownload] = await Promise.all([
        accept(artifactRefs.publicUrl({ params: { reference } }), [404]),
        accept(
          artifactRefs.resolve({
            headers: ownerHeaders,
            params: { reference },
            query: {},
          }),
          [200],
        ),
        accept(
          artifactDownloads.download({
            headers: ownerHeaders,
            params: { reference },
          }),
          [200],
        ),
      ]);
      const ownerBytes = await fetch(ownerResolve.body.url);
      expect(ownerBytes.status).toBe(200);
      await expect(ownerBytes.text()).resolves.toBe(
        "confidential attachment bytes",
      );
      expect(ownerDownload.body.kind).toBe("file");

      const strangerHeaders = signIn(stranger);
      await Promise.all([
        accept(
          artifactRefs.resolve({
            headers: strangerHeaders,
            params: { reference },
            query: {},
          }),
          [404],
        ),
        accept(
          artifactDownloads.download({
            headers: strangerHeaders,
            params: { reference },
          }),
          [404],
        ),
      ]);

      const madePublic = await accept(
        visibility.update({
          headers: signIn(member),
          params: { id: shareId },
          body: {
            audience: "public",
            expectedRevision: initialVisibility.body.revision,
          },
        }),
        [200],
      );
      const publicResolve = await accept(
        artifactRefs.publicUrl({ params: { reference } }),
        [200],
      );
      const publicBytes = await fetch(publicResolve.body.url);
      expect(publicBytes.status).toBe(200);
      await expect(publicBytes.text()).resolves.toBe(
        "confidential attachment bytes",
      );

      await accept(
        visibility.update({
          headers: signIn(member),
          params: { id: shareId },
          body: {
            audience: "private",
            expectedRevision: madePublic.body.revision,
          },
        }),
        [200],
      );
      await accept(artifactRefs.publicUrl({ params: { reference } }), [404]);
    },
  );

  it(
    "shared-thread-attachments-010 asks for a new share before restricting legacy public attachment copies on https://a.okou.io",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("OKOU_PUBLIC_ARTIFACTS_BASE_URL", "https://a.okou.io");
      const { member, tracker } = await setupProRunMember();
      const uploaded = await uploadStoredFile(member, {
        filename: "legacy.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("legacy public pdf bytes"),
        visibility: "public",
      });

      const launched = await sendPromptAndWaitForRun(member, tracker, {
        prompt: "Read the legacy PDF",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId: uploaded.id,
              filenameSnapshot: "legacy.pdf",
              contentType: "application/pdf",
            },
            { type: "text", text: "Read the legacy PDF" },
          ],
        },
      });

      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: launched.threadId },
          body: { eventIds: [launched.eventId] },
        }),
        [201],
      );
      const shareId = created.body.id;

      const beforeUpdate = await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );
      const attachmentUrl =
        beforeUpdate.body.messages[0]?.attachments?.[0]?.url;
      if (!attachmentUrl) {
        throw new Error("Expected the shared legacy attachment URL");
      }
      expect(new URL(attachmentUrl).origin).toBe("https://a.okou.io");

      const ownerHeaders = signIn(member);
      const [privateAttempt, orgAttempt] = await Promise.all([
        accept(
          visibility.update({
            headers: ownerHeaders,
            params: { id: shareId.toUpperCase() },
            body: { audience: "private", expectedRevision: null },
          }),
          [400],
        ),
        accept(
          visibility.update({
            headers: ownerHeaders,
            params: { id: shareId.toUpperCase() },
            body: { audience: "organization", expectedRevision: null },
          }),
          [400],
        ),
      ]);
      expect(privateAttempt.body.error.message).toContain("Create a new share");
      expect(orgAttempt.body.error.message).toContain("Create a new share");

      const afterUpdate = await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );
      expect(afterUpdate.body).toStrictEqual(beforeUpdate.body);
    },
  );
});
