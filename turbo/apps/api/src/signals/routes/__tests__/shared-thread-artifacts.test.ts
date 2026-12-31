import { readPersonalArtifacts } from "./helpers/personal-artifacts";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { hostRoutes } from "../host";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { hostedTextFile } from "./helpers/api-bdd-host-files";
import { randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";

import {
  CopyObjectCommand,
  DeleteObjectsCommand,
  GetObjectCommand,
} from "@aws-sdk/client-s3";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactOgContract } from "@okouai/api-contracts/contracts/artifact-og";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import {
  chatThreadByIdContract,
  chatThreadEventsContract,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { runnerDispatchEnvelopeSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import { runnersHeartbeatContract } from "@okouai/api-contracts/contracts/runners";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import {
  webhookCompleteContract,
  webhookStripeContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { ARTIFACT_OG_BRAND } from "@okouai/core/artifact-og";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { mockStripeClient } from "../../external/stripe-client";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactDownloadRoutes } from "../artifact-downloads";
import { artifactOgRoutes } from "../artifact-og";
import { artifactReferenceRoutes } from "../artifact-references";
import { chatEventsRoutes } from "../chat-events";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadDeleteRoutes } from "../chat-threads-delete";
import { runnersRoutes } from "../runners";
import { sharedThreadRoutes } from "../shared-threads";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksStripeRoutes } from "../webhooks-stripe";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { projectChatEventRows } from "./helpers/chat-event-test-reader";
import { mockClerkUsers } from "./helpers/clerk-users";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const ARTIFACT_LINK_PATTERN =
  /https:\/\/app\.okou\.ai\/artifacts\/[a-z0-9]{10}\.[a-z0-9]+/gu;

const context = testContext();
const bdd = createBddApi(context);
const chatCallbacks = createChatCallbacksApi(context);
const webhooks = createWebhookCallbackApi(context);

const authHeaders = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...sharedThreadRoutes,
    ...artifactFavoritesRoutes,
    ...artifactAccessRoutes,
    ...artifactCatalogRoutes,
    ...artifactReferenceRoutes,
    ...artifactDownloadRoutes,
    ...artifactOgRoutes,
    ...uploadsPrepareRoutes,
    ...uploadsCompleteRoutes,
    ...chatEventsRoutes,
    ...chatThreadDeleteRoutes,
    ...chatThreadRoutes,
    ...webhooksAgentCompleteRoutes,
    ...webhooksStripeRoutes,
    ...runnersRoutes,
  ],
});

const shares = app(sharedThreadsContract);
const catalog = app(artifactCatalogContract);
const artifactRefs = app(artifactReferencesContract);
const artifactDownloads = app(artifactDownloadsContract);
const artifactOg = app(artifactOgContract);
const uploads = app(uploadsContract);
const chatEvents = app(chatEventsContract);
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
  return authHeaders;
}

function requireOrgId(user: ApiTestUser): string {
  if (!user.orgId) {
    throw new Error("Expected member to belong to an organization");
  }
  return user.orgId;
}

function configureArtifactUrls(): void {
  mockEnv("APP_URL", "https://app.okou.ai");
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  mockEnv("R2_HOSTED_SITES_BUCKET_NAME", "test-hosted-sites");
  mockEnv("R2_PRIVATE_ARTIFACTS_BUCKET_NAME", "test-private-artifacts");
  mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://a.okou.io");
}

function buildProStripeFixture(actor: ApiTestUser, priceId: string) {
  const orgId = requireOrgId(actor);
  const suffix = randomUUID();
  const customerId = `cus_sta_${suffix}`;
  const subscriptionId = `sub_sta_${suffix}`;
  const invoiceId = `in_sta_${suffix}`;
  const periodEndUnix = Math.floor(now() / 1000) + 30 * 86_400;
  const customer = { id: customerId, object: "customer", metadata: { orgId } };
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
          id: `si_sta_${suffix}`,
          object: "subscription_item",
          price: { id: priceId, object: "price" },
          current_period_start: periodEndUnix - 30 * 86_400,
          current_period_end: periodEndUnix,
        },
      ],
    },
  };
  const invoicePaidEvent = {
    id: `evt_sta_${suffix}`,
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
  return {
    customer,
    subscription,
    invoicePaidEvent,
    signature: `t=1,v1=${suffix}`,
  };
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
    fixtures.map((item) => {
      return [item.customer.id, item.customer] as const;
    }),
  );
  const subscriptionsById = new Map(
    fixtures.map((item) => {
      return [item.subscription.id, item.subscription] as const;
    }),
  );
  const eventsBySignature = new Map(
    fixtures.map((item) => {
      return [item.signature, item.invoicePaidEvent] as const;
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
    fixtures.map((item) => {
      return accept(
        stripeWebhook.post({
          body: JSON.stringify(item.invoicePaidEvent),
          extraHeaders: { "stripe-signature": item.signature },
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
  context.registerRunnerControl(hostname, runnerId, 1);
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

function mockClerkMemberships(members: readonly ApiTestUser[]): void {
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
    (rawArgs?: unknown) => {
      const args =
        typeof rawArgs === "object" && rawArgs !== null ? rawArgs : undefined;
      const organizationId =
        args &&
        "organizationId" in args &&
        typeof args.organizationId === "string"
          ? args.organizationId
          : undefined;
      const userId =
        args && "userId" in args && Array.isArray(args.userId)
          ? args.userId.filter((id): id is string => {
              return typeof id === "string";
            })
          : undefined;
      const matched = members.filter((member) => {
        const orgOk = !organizationId || member.orgId === organizationId;
        const userOk = !userId || userId.includes(member.userId);
        return orgOk && userOk && member.orgId !== null;
      });
      return Promise.resolve({
        data: matched.map((member) => {
          return {
            role: member.orgRole ?? "org:admin",
            organization: { id: member.orgId },
            publicUserData: { userId: member.userId },
          };
        }),
      });
    },
  );
  context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
    id: members[0]?.orgId ?? "org_default",
    name: "Origin Workspace",
  });
}

async function setupProMember(options?: {
  readonly extraMembers?: readonly ApiTestUser[];
}) {
  configureArtifactUrls();
  const member = bdd.user();
  const orgId = requireOrgId(member);
  chatCallbacks.acceptChatObjectStorage();
  const storage = installSharedThreadStorage(context);
  context.mocks.axiom.ingest.mockResolvedValue(true);
  chatCallbacks.disableVapid();

  const members: readonly ApiTestUser[] = [
    member,
    ...(options?.extraMembers ?? []),
  ];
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
  mockClerkMemberships(members);

  const seedMemberships = async () => {
    const store = createStore();
    for (const actor of members) {
      if (actor.orgId) {
        await store.set(
          seedOrgMembership$,
          {
            orgId: actor.orgId,
            userId: actor.userId,
            role: actor.orgRole === "org:member" ? "member" : "admin",
            name: "Origin Workspace",
          },
          context.signal,
        );
      }
    }
  };

  const proOrgs = new Map<string, ApiTestUser>();
  for (const actor of members) {
    if (actor.orgId && !proOrgs.has(actor.orgId)) {
      proOrgs.set(actor.orgId, actor);
    }
  }

  const [runner] = await Promise.all([
    registerDirectRunnerForTest(),
    seedMemberships(),
    grantProMembers([...proOrgs.values()]),
  ]);

  const activeRuns = new Map<string, TrackedRun>();
  onTestFinished(async () => {
    context.mocks.ably.publish.mockResolvedValue(undefined);
    const runs = [...activeRuns.entries()];
    if (runs.length > 0) {
      await Promise.all(
        runs.map(([runId, run]) => {
          return accept(
            agentComplete.complete({
              headers: { authorization: `Bearer ${run.sandboxToken}` },
              body: {
                runId,
                exitCode: 0,
                completion: {},
              },
            }),
            [200, 404],
          );
        }),
      );
    }
  });

  async function sendVisibleMessage(
    actor: ApiTestUser,
    text: string,
    threadId?: string,
    parts: UserMessageInputDocument["parts"] = [{ type: "text", text }],
  ) {
    const clientEventId = randomUUID();
    const sent = await accept(
      chatEvents.send({
        headers: signIn(actor),
        body: {
          prompt: text,
          hasTextContent: true,
          clientEventId,
          model: null,
          userMessage: { version: 1, parts },
          ...(threadId === undefined ? {} : { threadId }),
        },
      }),
      [201],
    );
    const listed = await accept(
      threadEvents.rows({
        headers: signIn(actor),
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
    if (claimed?.runId) {
      const dispatched = runner.dispatchedRuns.get(claimed.runId);
      if (dispatched) {
        activeRuns.set(claimed.runId, {
          ...dispatched,
          threadId: sent.body.threadId,
        });
      }
      return {
        threadId: sent.body.threadId,
        runId: claimed.runId,
        eventId: claimed.id,
      };
    }
    const queued = events.find((event) => {
      return event.eventType === "input.prompt" && event.id === clientEventId;
    });
    if (!queued) {
      throw new Error("Expected a visible thread message");
    }
    return { threadId: sent.body.threadId, runId: null, eventId: queued.id };
  }

  async function completeActiveRun(runId: string) {
    const run = activeRuns.get(runId);
    if (!run) {
      return;
    }
    activeRuns.delete(runId);
    await accept(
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
  }

  return {
    member,
    orgId,
    storage,
    sendVisibleMessage,
    completeActiveRun,
    deleteThread(threadId: string) {
      return accept(
        chatThreadById.delete({
          headers: signIn(member),
          params: { id: threadId },
        }),
        [204],
      );
    },
  };
}

async function uploadPrivateFile(
  actor: ApiTestUser,
  file: {
    readonly filename: string;
    readonly contentType: string;
    readonly bytes: Buffer;
  },
) {
  const prepared = await accept(
    uploads.prepare({
      headers: signIn(actor),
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
  const putRes = await fetch(uploadUrl, {
    method: "PUT",
    headers: {
      "Content-Type": file.contentType,
      ...prepared.body.uploadHeaders,
    },
    body: new Uint8Array(file.bytes),
  });
  expect(putRes.status).toBe(200);
  const completed = await accept(
    uploads.complete({
      headers: signIn(actor),
      body: { id: prepared.body.id },
    }),
    [200],
  );
  return { ...completed.body, uploadUrl };
}

function referenceFromUrl(url: string): string {
  const parsed = new URL(url);
  expect(parsed.pathname.startsWith("/artifacts/")).toBeTruthy();
  return parsed.pathname.slice("/artifacts/".length);
}

function copyCommandsFromS3(): readonly CopyObjectCommand[] {
  return context.mocks.s3.send.mock.calls
    .map(([command]) => {
      return command;
    })
    .filter((command): command is CopyObjectCommand => {
      return command instanceof CopyObjectCommand;
    });
}

function deletedKeysFromS3(): readonly string[] {
  return context.mocks.s3.send.mock.calls
    .map(([command]) => {
      return command;
    })
    .filter((command): command is DeleteObjectsCommand => {
      return command instanceof DeleteObjectsCommand;
    })
    .flatMap((command) => {
      return (command.input.Delete?.Objects ?? []).flatMap((entry) => {
        return entry.Key ? [entry.Key] : [];
      });
    });
}

async function sharedCatalogEntries(member: ApiTestUser, threadId: string) {
  const listed = await readPersonalArtifacts(context, signIn(member), {
    kind: "shared-thread",
    chatThreadId: threadId,
  });
  return listed.artifacts;
}

async function shareAndRead(
  member: ApiTestUser,
  threadId: string,
  eventIds: string[],
) {
  const created = await accept(
    shares.create({
      headers: signIn(member),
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
}

describe("shared-thread-artifacts", () => {
  it(
    "shared-thread-artifacts-004 preserves existing snapshot links and qualifies hostless ones when sharing them again",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage, completeActiveRun } =
        await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "brief.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("snapshot brief bytes"),
      });

      const firstMsg = await sendVisibleMessage(member, `See ${uploaded.url}`);
      if (firstMsg.runId) {
        await completeActiveRun(firstMsg.runId);
      }

      const firstShare = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: firstMsg.threadId },
          body: { eventIds: [firstMsg.eventId] },
        }),
        [201],
      );
      const firstRead = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: firstShare.body.id },
        }),
        [200],
      );
      const [snapshotLink] =
        firstRead.body.messages[0]?.content.match(ARTIFACT_LINK_PATTERN) ?? [];
      if (!snapshotLink) {
        throw new Error("Expected snapshot link in first share");
      }
      const hostlessPath = new URL(snapshotLink).pathname;
      const originalSecondText = `${snapshotLink} ${hostlessPath}`;

      const secondMsg = await sendVisibleMessage(
        member,
        originalSecondText,
        firstMsg.threadId,
      );
      const secondShare = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: firstMsg.threadId },
          body: { eventIds: [secondMsg.eventId] },
        }),
        [201],
      );
      const secondRead = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: secondShare.body.id },
        }),
        [200],
      );
      expect(secondRead.body.messages[0]?.content).toBe(
        `${snapshotLink} ${snapshotLink}`,
      );
      expect(copyCommandsFromS3()).toHaveLength(1);

      const sourceRows = await accept(
        threadEvents.rows({
          headers: signIn(member),
          params: { threadId: firstMsg.threadId },
          query: { sinceSeqId: 0, limit: 50 },
        }),
        [200],
      );
      const projected = projectChatEventRows(sourceRows.body.rows);
      expect(JSON.stringify(projected)).toContain(originalSecondText);

      await accept(
        shares.delete({
          headers: signIn(member),
          params: { id: firstShare.body.id },
        }),
        [204],
      );
      await accept(
        shares.get({
          headers: signIn(null),
          params: { id: secondShare.body.id },
        }),
        [200],
      );
      await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: referenceFromUrl(snapshotLink) },
          query: {},
        }),
        [404],
      );
    },
  );

  it("publishes local Agent mentions without device IDs or session names", async () => {
    const { member, sendVisibleMessage } = await setupProMember();
    const mention = {
      type: "agent_session",
      deviceId: randomUUID(),
      sessionName: "private-build",
    } as const;
    const msg = await sendVisibleMessage(member, "Review", undefined, [
      mention,
      { type: "feedback", quote: "Review", note: [mention] },
    ]);
    const messages = await shareAndRead(member, msg.threadId, [msg.eventId]);
    expect(messages[0]?.content).toBe(
      "@Agent\n\nThe user quoted this part of your reply:\n\n> Review\n\n@Agent",
    );
    expect(JSON.stringify(messages)).not.toContain(mention.deviceId);
    expect(JSON.stringify(messages)).not.toContain(mention.sessionName);
  });

  it(
    "shared-thread-artifacts-026 keeps workspace paths literal without publishing the matching owned file",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const file = await uploadPrivateFile(member, {
        filename: "private.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("private report"),
      });
      const path = `Reports${new URL(file.url).pathname}`;
      const mention = {
        type: "workspace_file",
        workspaceId: randomUUID(),
        path,
        entryKind: "file",
      } as const;
      const msg = await sendVisibleMessage(member, `@${path}`, undefined, [
        mention,
        { type: "feedback", quote: "Review", note: [mention] },
      ]);
      const beforeShare = context.mocks.s3.send.mock.calls.length;
      const messages = await shareAndRead(member, msg.threadId, [msg.eventId]);
      expect(messages[0]?.content).toBe(
        `@${path}\n\nThe user quoted this part of your reply:\n\n> Review\n\n@${path}`,
      );
      const reads = context.mocks.s3.send.mock.calls
        .slice(beforeShare)
        .filter(([command]) => {
          return (
            command instanceof GetObjectCommand &&
            command.input.Key?.startsWith("artifact-references/")
          );
        });
      expect(reads).toHaveLength(0);
      expect(copyCommandsFromS3()).toHaveLength(0);
    },
  );

  it(
    "shared-thread-artifacts-027 keeps links clickable on both sides of workspace labels in prompts and feedback",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const file = await uploadPrivateFile(member, {
        filename: "brief.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("public brief"),
      });
      const path = new URL(file.url).pathname;
      const workspaceId = randomUUID();
      const skill = {
        type: "workspace_skill",
        workspaceId,
        name: "artifacts/ab12cd34ef.pdf",
        path: "skills/review/SKILL.md",
        scope: "workspace",
      } as const;
      const msg = await sendVisibleMessage(member, "Review", undefined, [
        { type: "text", text: "https://example.org/wiki/Plan_(draft)" },
        skill,
        { type: "text", text: path },
        skill,
        { type: "text", text: "HTTPS://example.org/summary" },
        {
          type: "feedback",
          quote: "Review",
          note: [
            {
              type: "workspace_file",
              workspaceId,
              path: `Reports${path} `,
              entryKind: "file",
            },
            { type: "text", text: "[brief](/artifacts/" },
            { type: "text", text: `${referenceFromUrl(file.url)})` },
            skill,
          ],
        },
      ]);
      const messages = await shareAndRead(member, msg.threadId, [msg.eventId]);
      // Resolve the whole URL a reader sees, including any accidental suffix.
      const link = messages[0]?.content.split(/\s+/u)[2];
      expect(link).toMatch(ARTIFACT_LINK_PATTERN);
      expect(messages[0]?.content).toBe(
        `https://example.org/wiki/Plan_(draft) /${skill.name} ${link} /${skill.name} HTTPS://example.org/summary\n\nThe user quoted this part of your reply:\n\n> Review\n\n@Reports${path} [brief](${link}) /${skill.name}`,
      );
      expect(copyCommandsFromS3()).toHaveLength(1);
      const resolved = await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: referenceFromUrl(link!) },
          query: {},
        }),
        [200],
      );
      await expect((await fetch(resolved.body.url)).text()).resolves.toBe(
        "public brief",
      );
    },
  );

  it(
    "shared-thread-artifacts-028 shares a workspace path without requiring a matching artifact",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const path = "Reports/artifacts/ab12cd34ef.pdf";
      const msg = await sendVisibleMessage(member, `@${path}`, undefined, [
        {
          type: "workspace_file",
          workspaceId: randomUUID(),
          path,
          entryKind: "file",
        },
      ]);
      const messages = await shareAndRead(member, msg.threadId, [msg.eventId]);
      expect(messages[0]?.content).toBe(`@${path}`);
    },
  );

  it(
    "shared-thread-artifacts-005 resolves a public snapshot to copied bytes without exposing its private source or management APIs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const outsider = bdd.user({ orgId: null });
      const { member, storage, sendVisibleMessage } = await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "report.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Report snapshot bytes"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const shareId = created.body.id;
      const read = await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );
      const snapshotRef = referenceFromUrl(read.body.messages[0]!.content);
      const originalRef = referenceFromUrl(uploaded.url);

      const anonResolve = await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: snapshotRef },
          query: {},
        }),
        [200],
      );
      expect(anonResolve.body.filename).toBe("report.pdf");
      expect(anonResolve.body.contentType).toBe("application/pdf");
      expect(anonResolve.body.url).toContain(`/thread-shares/${shareId}/`);
      expect(anonResolve.body.previewImageUrl).toBeUndefined();
      expect(anonResolve.headers.get("cache-control")).toBe(
        "private, no-store",
      );

      const outsiderDownload = await accept(
        artifactDownloads.download({
          headers: signIn(outsider),
          params: { reference: snapshotRef },
        }),
        [200],
      );
      expect(outsiderDownload.body).toMatchObject({
        kind: "file",
        url: anonResolve.body.downloadUrl,
      });

      const outsiderFiles = await accept(
        artifactDownloads.files({
          headers: signIn(outsider),
          params: { reference: snapshotRef },
        }),
        [404],
      );
      expect(outsiderFiles.status).toBe(404);
      await accept(
        artifactDownloads.publicFiles({ params: { reference: snapshotRef } }),
        [404],
      );

      const publicView = await accept(
        artifactRefs.publicUrl({ params: { reference: snapshotRef } }),
        [200],
      );
      expect(publicView.body.url).toBe(anonResolve.body.url);
      expect(publicView.body.preview).toStrictEqual({
        filename: "report.pdf",
        contentType: "application/pdf",
      });

      await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: originalRef },
          query: {},
        }),
        [401],
      );
      await accept(
        artifactRefs.publicUrl({ params: { reference: originalRef } }),
        [404],
      );

      for (const kind of ["file", "html", "artifact"] as const) {
        await accept(
          artifactRefs.resolve({
            headers: signIn(member),
            params: { reference: snapshotRef },
            query: { kind },
          }),
          [404],
        );
      }

      storage.removeUpload(uploaded.uploadUrl);
      const afterSourceDeleteBytes = await fetch(anonResolve.body.url);
      expect(afterSourceDeleteBytes.status).toBe(200);
      await expect(afterSourceDeleteBytes.text()).resolves.toBe(
        "Report snapshot bytes",
      );
      const afterSourceDeleteDownload = await accept(
        artifactDownloads.download({
          headers: signIn(outsider),
          params: { reference: snapshotRef },
        }),
        [200],
      );
      expect(afterSourceDeleteDownload.body).toStrictEqual(
        outsiderDownload.body,
      );

      await accept(
        shares.delete({ headers: signIn(member), params: { id: shareId } }),
        [204],
      );
      await accept(
        artifactDownloads.download({
          headers: signIn(outsider),
          params: { reference: snapshotRef },
        }),
        [404],
      );
    },
  );

  it(
    "shared-thread-artifacts-012 independent thread snapshots use different short references and revoke separately",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "dual.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Dual snapshot PDF"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);

      const firstShare = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const secondShare = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );

      const firstRead = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: firstShare.body.id },
        }),
        [200],
      );
      const secondRead = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: secondShare.body.id },
        }),
        [200],
      );
      const firstLink = firstRead.body.messages[0]!.content;
      const secondLink = secondRead.body.messages[0]!.content;
      expect(firstLink).toMatch(
        /^https:\/\/app\.okou\.ai\/artifacts\/[a-z0-9]{10}\.pdf$/u,
      );
      expect(secondLink).toMatch(
        /^https:\/\/app\.okou\.ai\/artifacts\/[a-z0-9]{10}\.pdf$/u,
      );
      expect(firstLink).not.toBe(secondLink);

      const favorites = app(artifactFavoritesContract);
      const relations: string[] = [];
      for (const share of [firstShare, secondShare]) {
        const added = await accept(
          favorites.create({
            headers: signIn(member),
            body: { url: `https://app.okou.ai/share/threads/${share.body.id}` },
          }),
          [200],
        );
        relations.push(added.body.artifactId);
      }
      const listed = await accept(
        favorites.list({ headers: signIn(member), query: {} }),
        [200],
      );
      expect(listed.body.favorites).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            artifactId: relations[0],
            artifact: expect.objectContaining({
              sharedThreadId: firstShare.body.id,
            }),
          }),
          expect.objectContaining({
            artifactId: relations[1],
            artifact: expect.objectContaining({
              sharedThreadId: secondShare.body.id,
            }),
          }),
        ]),
      );

      await accept(
        shares.delete({
          headers: signIn(member),
          params: { id: firstShare.body.id },
        }),
        [204],
      );

      const remaining = await accept(
        favorites.list({ headers: signIn(member), query: {} }),
        [200],
      );
      expect(
        remaining.body.favorites.find((row) => {
          return row.artifactId === relations[0];
        })?.artifact,
      ).toBeNull();
      expect(
        remaining.body.favorites.find((row) => {
          return row.artifactId === relations[1];
        })?.artifact,
      ).toMatchObject({ sharedThreadId: secondShare.body.id });

      await accept(
        shares.get({
          headers: signIn(null),
          params: { id: firstShare.body.id },
        }),
        [404],
      );
      await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: referenceFromUrl(firstLink) },
          query: {},
        }),
        [404],
      );
      await accept(
        artifactRefs.publicUrl({
          params: { reference: referenceFromUrl(firstLink) },
        }),
        [404],
      );

      const secondAfter = await accept(
        shares.get({
          headers: signIn(null),
          params: { id: secondShare.body.id },
        }),
        [200],
      );
      expect(secondAfter.body.messages[0]?.content).toBe(secondLink);
      const secondResolved = await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: referenceFromUrl(secondLink) },
          query: {},
        }),
        [200],
      );
      expect(secondResolved.body.url).toContain(
        `/thread-shares/${secondShare.body.id}/`,
      );
    },
  );

  it(
    "shared-thread-artifacts-013 share owner deletion revokes a snapshot and preserves the private original",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, orgId, sendVisibleMessage } = await setupProMember();
      const teammate = bdd.user({ orgId, orgRole: "org:member" });
      const uploaded = await uploadPrivateFile(member, {
        filename: "revoke-share.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Owner delete PDF"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const shareId = created.body.id;
      const before = await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );
      const snapshotRef = referenceFromUrl(before.body.messages[0]!.content);

      await accept(
        shares.delete({ headers: signIn(teammate), params: { id: shareId } }),
        [404],
      );
      await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );

      await accept(
        shares.delete({ headers: signIn(member), params: { id: shareId } }),
        [204],
      );

      await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [404],
      );
      await accept(shares.meta({ params: { id: shareId } }), [404]);
      await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: snapshotRef },
          query: {},
        }),
        [404],
      );
      await accept(
        artifactRefs.publicUrl({ params: { reference: snapshotRef } }),
        [404],
      );

      expect(
        deletedKeysFromS3().some((key) => {
          return key.includes(`/thread-shares/${shareId}/`);
        }),
      ).toBeTruthy();

      const originalResolve = await accept(
        artifactRefs.resolve({
          headers: signIn(member),
          params: { reference: referenceFromUrl(uploaded.url) },
          query: {},
        }),
        [200],
      );
      const originalBytes = await fetch(originalResolve.body.url);
      expect(originalBytes.status).toBe(200);
      await expect(originalBytes.text()).resolves.toBe("Owner delete PDF");
    },
  );

  it(
    "shared-thread-artifacts-014 catalog owner deletion revokes a snapshot and preserves the private original",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, orgId, sendVisibleMessage } = await setupProMember();
      const teammate = bdd.user({ orgId, orgRole: "org:member" });
      const uploaded = await uploadPrivateFile(member, {
        filename: "revoke-catalog.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Catalog delete PDF"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const shareId = created.body.id;
      const before = await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );
      const snapshotRef = referenceFromUrl(before.body.messages[0]!.content);

      await accept(
        shares.delete({ headers: signIn(teammate), params: { id: shareId } }),
        [404],
      );
      await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );

      const entries = await sharedCatalogEntries(member, msg.threadId);
      const catalogEntry = entries.find((entry) => {
        return (
          entry.kind === "shared-thread" && entry.sharedThreadId === shareId
        );
      });
      if (!catalogEntry) {
        throw new Error("Expected shared-thread catalog entry");
      }

      await accept(
        catalog.delete({
          headers: signIn(member),
          params: { artifactId: catalogEntry.id },
        }),
        [200],
      );

      await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [404],
      );
      await accept(shares.meta({ params: { id: shareId } }), [404]);
      await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: snapshotRef },
          query: {},
        }),
        [404],
      );
      await accept(
        artifactRefs.publicUrl({ params: { reference: snapshotRef } }),
        [404],
      );

      expect(
        deletedKeysFromS3().some((key) => {
          return key.includes(`/thread-shares/${shareId}/`);
        }),
      ).toBeTruthy();

      const originalResolve = await accept(
        artifactRefs.resolve({
          headers: signIn(member),
          params: { reference: referenceFromUrl(uploaded.url) },
          query: {},
        }),
        [200],
      );
      const originalBytes = await fetch(originalResolve.body.url);
      expect(originalBytes.status).toBe(200);
      await expect(originalBytes.text()).resolves.toBe("Catalog delete PDF");
    },
  );

  it(
    "shared-thread-artifacts-015 clerk organization deletion preserves published snapshot access and bytes",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, orgId, sendVisibleMessage } = await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "org-delete.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Survives org deletion"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const shareBefore = await accept(
        shares.get({ headers: signIn(null), params: { id: created.body.id } }),
        [200],
      );

      context.mocks.stripe.subscriptions.list.mockResolvedValue({
        data: [],
        has_more: false,
      });
      webhooks.configureClerkWebhookSecret();
      webhooks.verifyNextClerkWebhook({
        type: "organization.deleted",
        data: { id: orgId },
      });
      await webhooks.requestClerkWebhook("{}", {}, [200]);

      const shareAfter = await accept(
        shares.get({ headers: signIn(null), params: { id: created.body.id } }),
        [200],
      );
      expect(shareAfter.body).toStrictEqual(shareBefore.body);
      expect(deletedKeysFromS3()).toStrictEqual([]);
    },
  );

  it(
    "shared-thread-artifacts-017 publication rechecks current ownership after allocating its durable snapshot",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "recheck.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Recheck membership PDF"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);

      context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
        { data: [] },
      );

      await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [400],
      );

      expect(copyCommandsFromS3()).toStrictEqual([]);
      await expect(
        sharedCatalogEntries(member, msg.threadId),
      ).resolves.toStrictEqual([]);
    },
  );

  it(
    "preserves external URLs without looking up or copying the files named in their paths",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "private.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Unshared file"),
      });
      const path = new URL(uploaded.url).pathname;
      const text = [
        `HTTPS://example.org${path}`,
        `[report](https://example.org/files(v2)${path})`,
        `https://example.org/docs)𠀀${path}`,
        "https://example.org/docs]𝟚/artifacts/ab12cd34ef.pdf",
        "hTtP://example.org/artifacts/ab12cd34ef.pdf",
        "https://example.org/files(v2(draft))/artifacts/ab12cd34ef.pdf",
        "https://[2001:db8::1]/artifacts/ab12cd34ef.pdf",
        "https://example.org/O'Reilly/artifacts/ab12cd34ef.pdf",
        "https://example.org/search?name='v2'&doc=/artifacts/ab12cd34ef.pdf",
        "https://example.org/files('draft',2)/artifacts/ab12cd34ef.pdf",
        '<a href="https://example.org/files[1](/artifacts/ab12cd34ef.pdf)">report</a>',
        `https://example.org/files[1](v2)-draft${path}`,
        `[report](https://example.org/v2\\)${path})`,
      ].join(" ");
      const msg = await sendVisibleMessage(member, text);
      const beforeShare = context.mocks.s3.send.mock.calls.length;
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const read = await accept(
        shares.get({ headers: signIn(null), params: { id: created.body.id } }),
        [200],
      );
      expect(read.body.messages[0]?.content).toBe(text);
      expect(copyCommandsFromS3()).toHaveLength(0);
      expect(
        context.mocks.s3.send.mock.calls
          .slice(beforeShare)
          .filter(([command]) => {
            return (
              command instanceof GetObjectCommand &&
              command.input.Key?.startsWith("artifact-references/")
            );
          }),
      ).toHaveLength(0);
    },
  );

  it(
    "shared-thread-artifacts-024 shares distinct files and reuses a reference for repeated links",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      const fileA = await uploadPrivateFile(member, {
        filename: "a.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Original generated PDF"),
      });
      const fileB = await uploadPrivateFile(member, {
        filename: "b.pdf",
        contentType: "application/pdf",
        bytes: Buffer.from("Another dependency"),
      });

      const path = new URL(fileA.url).pathname;
      const external = `https://example.org/files(v2)${path}`;
      const uploadPath = `/docs)𠀀/../api/web/file-url?file_id=${fileA.id}`;
      const msg = await sendVisibleMessage(
        member,
        [
          `${external}[first](${path})? [second](${fileB.url}), third ${fileA.url}.`,
          `<link rel='prefetch' href='${fileA.url}'/>`,
          `${path}[View online](${external})`,
          `${external}[![preview](https://example.org/preview.png)](${fileB.url})`,
          `['https://example.org/?q=','${path}']`,
          `https://example.org${uploadPath} https://api.okou.ai${uploadPath}`,
        ].join(" "),
      );
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const read = await accept(
        shares.get({ headers: signIn(null), params: { id: created.body.id } }),
        [200],
      );
      const links =
        read.body.messages[0]?.content.match(ARTIFACT_LINK_PATTERN) ?? [];
      expect(links).toHaveLength(8);
      expect(links[0]).toBe(links[2]);
      expect(links[0]).not.toBe(links[1]);
      expect(read.body.messages[0]?.content).toBe(
        [
          `${external}[first](${links[0]})? [second](${links[1]}), third ${links[0]}.`,
          `<link rel='prefetch' href='${links[0]}'/>`,
          `${links[0]}[View online](${external})`,
          `${external}[![preview](https://example.org/preview.png)](${links[1]})`,
          `['https://example.org/?q=','${links[0]}']`,
          `https://example.org${uploadPath} ${links[0]}`,
        ].join(" "),
      );

      const resolvedA = await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: referenceFromUrl(links[0]!) },
          query: {},
        }),
        [200],
      );
      const resolvedB = await accept(
        artifactRefs.resolve({
          headers: signIn(null),
          params: { reference: referenceFromUrl(links[1]!) },
          query: {},
        }),
        [200],
      );
      const bytesA = await fetch(resolvedA.body.url);
      const bytesB = await fetch(resolvedB.body.url);
      expect(bytesA.status).toBe(200);
      expect(bytesB.status).toBe(200);
      await expect(bytesA.text()).resolves.toBe("Original generated PDF");
      await expect(bytesB.text()).resolves.toBe("Another dependency");
    },
  );

  it(
    "shared-thread-artifacts-025 oG uses the published thread snapshot and revokes its old image URL with the parent share",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, storage, sendVisibleMessage } = await setupProMember();
      const uploaded = await uploadPrivateFile(member, {
        filename: "published.png",
        contentType: "image/png",
        bytes: Buffer.from("png-snapshot-bytes"),
      });
      const msg = await sendVisibleMessage(member, uploaded.url);
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const shareId = created.body.id;
      const read = await accept(
        shares.get({ headers: signIn(null), params: { id: shareId } }),
        [200],
      );
      const snapshotRef = referenceFromUrl(read.body.messages[0]!.content);
      const originalRef = referenceFromUrl(uploaded.url);

      storage.removeUpload(uploaded.uploadUrl);

      const metadata = await accept(
        artifactOg.metadata({
          query: { kind: "reference", id: snapshotRef },
        }),
        [200],
      );
      expect(metadata.body.available).toBeTruthy();
      if (!metadata.body.available) {
        throw new Error("Expected OG metadata to be available");
      }
      expect(metadata.body.title).toBe("published.png");
      expect(metadata.body.imageUrl).toContain("/api/artifact-og/image");
      expect(metadata.body.imageUrl).toContain(snapshotRef);

      const versionMatch = /version=([a-f0-9]+)/u.exec(metadata.body.imageUrl);
      const version = versionMatch?.[1];
      if (!version) {
        throw new Error("Expected version parameter in OG image URL");
      }

      const defaultImage = await accept(
        artifactOg.image({
          query: { kind: "reference", id: snapshotRef, version },
        }),
        [302],
      );
      const defaultLocation = defaultImage.headers.get("location") ?? "";
      expect(defaultLocation).toContain(`/thread-shares/${shareId}/`);
      expect(defaultLocation).toContain("published.png");

      const signedGetCall = [...context.mocks.s3.getSignedUrl.mock.calls]
        .reverse()
        .find(([, command]) => {
          return (
            command instanceof GetObjectCommand &&
            command.input.Key?.includes(`/thread-shares/${shareId}/`) &&
            command.input.ResponseCacheControl ===
              "private, no-store, must-revalidate"
          );
        });
      expect(signedGetCall?.[2]).toMatchObject({ expiresIn: 60 });

      const slackImage = await accept(
        artifactOg.image({
          query: {
            kind: "reference",
            id: snapshotRef,
            version,
            variant: "slack",
          },
        }),
        [302],
      );
      expect(slackImage.headers.get("location")).toBe(defaultLocation);

      const originalMeta = await accept(
        artifactOg.metadata({
          query: { kind: "reference", id: originalRef },
        }),
        [200],
      );
      expect(originalMeta.body).toStrictEqual({ available: false });

      await accept(
        shares.delete({ headers: signIn(member), params: { id: shareId } }),
        [204],
      );

      const afterDeleteMeta = await accept(
        artifactOg.metadata({
          query: { kind: "reference", id: snapshotRef },
        }),
        [200],
      );
      expect(afterDeleteMeta.body).toStrictEqual({ available: false });

      const afterDeleteImage = await accept(
        artifactOg.image({
          query: { kind: "reference", id: snapshotRef, version },
        }),
        [302],
      );
      expect(afterDeleteImage.headers.get("location")).toBe(
        ARTIFACT_OG_BRAND.imageUrl,
      );
      expect(afterDeleteImage.headers.get("cache-control")).toBe(
        "private, no-store",
      );
    },
  );
  it(
    "lists every original hosted member linked in a conversation and refuses a restricted site",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { member, sendVisibleMessage } = await setupProMember();
      installArtifactStorageHttp(context);
      const host = createHostBddApi(context);
      const bodies = new Map([
        ["/index.html", "<h1>Snapshot home</h1>"],
        ["/about.html", "<h1>Snapshot about</h1>"],
      ]);
      const prepared = await host.prepareHostedSite(member, {
        site: `download-${randomUUID().slice(0, 8)}`,
        title: "Snapshot publication",
        visibility: "public",
        artifactKind: "hosted-site",
        spaFallback: false,
        files: [...bodies].map(([path, body]) => {
          return hostedTextFile(path, body);
        }),
      });
      for (const upload of prepared.uploads) {
        const response = await fetch(upload.uploadUrl, {
          method: "PUT",
          headers: upload.headers,
          body: bodies.get(upload.path),
        });
        expect(response.status).toBe(200);
      }
      const completed = await host.completeHostedSite(
        member,
        prepared.deploymentId,
      );
      const msg = await sendVisibleMessage(
        member,
        completed.aliasUrl ?? completed.url,
      );
      const created = await accept(
        shares.create({
          headers: signIn(member),
          params: { threadId: msg.threadId },
          body: { eventIds: [msg.eventId] },
        }),
        [201],
      );
      const read = await accept(
        shares.get({ headers: signIn(null), params: { id: created.body.id } }),
        [200],
      );
      // Current hosted links retain their website's own authority.
      expect(read.body.messages[0]!.content).toBe(
        completed.aliasUrl ?? completed.url,
      );
      const hosted = setupApp({ context, routes: hostRoutes })(hostContract);
      const list = () => {
        return hosted.publicFiles({
          params: { publicSlug: prepared.publicSlug },
          query: { hostname: `${prepared.publicSlug}.okou.app` },
        });
      };
      signIn(null);
      const listed = await accept(list(), [200]);
      expect(listed.body.deploymentId).toBe(prepared.deploymentId);
      expect(
        listed.body.files.map((file) => {
          return file.path;
        }),
      ).toStrictEqual(["/about.html", "/index.html"]);
      expect(listed.body.downloadExpiresAt).toBeDefined();
      for (const file of listed.body.files) {
        expect(new URL(file.downloadUrl).pathname).toMatch(
          /^\/\.okou\/download\/[a-f0-9]{48}$/u,
        );
        expect(new URL(file.downloadUrl).searchParams.get("path")).toBe(
          file.path,
        );
        expect(file.size).toBe(Buffer.byteLength(bodies.get(file.path)!));
        expect(file.sha256).toBe(
          hostedTextFile(file.path, bodies.get(file.path)!).sha256,
        );
      }
      await accept(
        app(artifactAccessContract).updateVisibility({
          headers: signIn(member),
          params: { artifactId: prepared.siteId },
          body: { visibility: "private" },
        }),
        [200],
      );
      signIn(null);
      await accept(list(), [404]);
    },
  );
});
