import { randomUUID } from "node:crypto";
import {
  chatThreadMetadataContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { chatThreadGetRoutes } from "../chat-threads-get";
import { connectorAccountRoutes } from "../connector-accounts";
import { builtinConnectorsRoutes } from "../connectors";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { userPreferencesRoutes } from "../user-preferences";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const openaiTarget = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "openai" as const,
});
const chatThreadEventsRoutes = Object.freeze(
  chatThreadRoutes.filter(({ route }) => {
    return route === chatThreadsContract.events;
  }),
);
const runCredentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
});

const runThreadsApi = setupApp({
  context,
  routes: chatThreadCreateRoutes,
})(chatThreadsContract);
const threadEventsApi = setupApp({
  context,
  routes: chatThreadEventsRoutes,
})(chatThreadsContract);
const metadataApi = setupApp({
  context,
  routes: chatThreadGetRoutes,
})(chatThreadMetadataContract);
const runConnectorAccountsApi = setupApp({
  context,
  routes: runConnectorAccountRoutes,
})(runConnectorAccountsContract);
const runBuiltinConnectApi = setupApp({
  context,
  routes: builtinConnectorsRoutes,
})(builtinConnectorManualGrantContract);
const connectorAccountsApi = setupApp({
  context,
  routes: connectorAccountRoutes,
})(connectorAccountsContract);
const userPreferencesApi = setupApp({
  context,
  routes: userPreferencesRoutes,
})(userPreferencesContract);

function signIn(userId: string, orgId: string) {
  createRouteMocks(context).clerk.session(userId, orgId, "org:admin");
  return headers;
}

function bearerHeaders(token: string) {
  return { authorization: `Bearer ${token}` };
}

function requireOrgId(actor: ApiTestUser): string {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  return actor.orgId;
}

async function connectOpenAiAccount(
  authHeaders: { readonly authorization: string },
  displayName: string,
) {
  const connected = await accept(
    runBuiltinConnectApi.connect({
      headers: authHeaders,
      params: { connectorSlug: "openai" },
      body: {
        authMethod: "api-token",
        values: { apiKey: `sk-test-${randomUUID()}` },
        account: { intent: "add", displayName },
      },
    }),
    [200],
  );
  return connected.body.connectionId;
}

async function createdEventsFor(
  authHeaders: { readonly authorization: string },
  threadId: string,
) {
  const response = await accept(
    threadEventsApi.events({ headers: authHeaders, query: {} }),
    [200],
  );
  return response.body.events.filter((event) => {
    return event.chatThreadId === threadId && event.kind === "created";
  });
}

describe("POST /api/chat-threads", () => {
  it(
    "chat-threads-create-020 answers a client thread id owned by another member like a missing thread",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const owner = bdd.user();
      const otherWorkspaceMember = bdd.user();
      const ownerTokenHeaders = bearerHeaders(
        await runCredentials.okouToken(owner),
      );
      const otherTokenHeaders = bearerHeaders(
        await runCredentials.okouToken(otherWorkspaceMember),
      );

      const clientThreadId = randomUUID();
      await accept(
        runThreadsApi.create({
          headers: ownerTokenHeaders,
          body: {
            clientThreadId,
            title: "Owner thread",
            model: null,
          },
        }),
        [201],
      );

      const colliding = await accept(
        runThreadsApi.create({
          headers: otherTokenHeaders,
          body: {
            clientThreadId,
            title: "Colliding thread",
            model: null,
          },
        }),
        [404],
      );
      expect(colliding.body).toStrictEqual({
        error: {
          code: "NOT_FOUND",
          message: "Chat thread not found",
        },
      });

      const ownerMetadata = await accept(
        metadataApi.get({
          headers: ownerTokenHeaders,
          params: { id: clientThreadId },
        }),
        [200],
      );
      expect(ownerMetadata.body.title).toBe("Owner thread");
    },
  );

  it(
    "chat-threads-create-001 always reports cloudBrowserEnabled true regardless of preference updates and preserves idempotent replay",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user();
      const orgId = requireOrgId(actor);
      const tokenHeaders = bearerHeaders(await runCredentials.okouToken(actor));
      await createRunsApi(context).ensurePersonalSubscriptionModel(actor, {
        model: "claude-sonnet-5-5",
      });
      await accept(
        userPreferencesApi.update({
          headers: signIn(actor.userId, orgId),
          body: { cloudBrowserEnabledByDefault: true },
        }),
        [200],
      );

      const firstClientThreadId = randomUUID();
      const firstCreated = await accept(
        runThreadsApi.create({
          headers: tokenHeaders,
          body: { clientThreadId: firstClientThreadId },
        }),
        [201],
      );
      const firstEvents = await createdEventsFor(
        tokenHeaders,
        firstCreated.body.id,
      );
      expect(firstEvents).toHaveLength(1);
      expect(firstEvents).toMatchObject([{ cloudBrowserEnabled: true }]);

      await accept(
        userPreferencesApi.update({
          headers: signIn(actor.userId, orgId),
          body: { cloudBrowserEnabledByDefault: false },
        }),
        [200],
      );

      const replayed = await accept(
        runThreadsApi.create({
          headers: tokenHeaders,
          body: { clientThreadId: firstClientThreadId },
        }),
        [201],
      );
      expect(replayed.body.id).toBe(firstCreated.body.id);
      const [firstMetadata, replayedEvents] = await Promise.all([
        accept(
          metadataApi.get({
            headers: tokenHeaders,
            params: { id: firstCreated.body.id },
          }),
          [200],
        ),
        createdEventsFor(tokenHeaders, firstCreated.body.id),
      ]);
      expect(firstMetadata.body).toMatchObject({ cloudBrowserEnabled: true });
      expect(replayedEvents).toHaveLength(1);

      const secondClientThreadId = randomUUID();
      const secondCreated = await accept(
        runThreadsApi.create({
          headers: tokenHeaders,
          body: { clientThreadId: secondClientThreadId },
        }),
        [201],
      );
      const [secondMetadata, secondEvents] = await Promise.all([
        accept(
          metadataApi.get({
            headers: tokenHeaders,
            params: { id: secondCreated.body.id },
          }),
          [200],
        ),
        createdEventsFor(tokenHeaders, secondCreated.body.id),
      ]);
      expect(secondMetadata.body).toMatchObject({ cloudBrowserEnabled: true });
      expect(secondEvents).toHaveLength(1);
      expect(secondEvents).toMatchObject([{ cloudBrowserEnabled: true }]);
    },
  );

  it(
    "chat-threads-create-005 repairs selected and inherited accounts during deletion",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user();
      const orgId = requireOrgId(actor);
      const run = await runCredentials.forActor(actor);
      const tokenHeaders = bearerHeaders(run.token);
      const [firstId, unselectedChat] = await Promise.all([
        connectOpenAiAccount(signIn(actor.userId, orgId), "First"),
        accept(
          runThreadsApi.create({
            headers: tokenHeaders,
            body: { model: null },
          }),
          [201],
        ),
      ]);
      const secondId = await connectOpenAiAccount(
        signIn(actor.userId, orgId),
        "Second",
      );
      await accept(
        runConnectorAccountsApi.select({
          headers: tokenHeaders,
          body: { target: openaiTarget, connectionId: secondId },
        }),
        [200],
      );

      const impact = await accept(
        connectorAccountsApi.deletionImpact({
          headers: signIn(actor.userId, orgId),
          params: { connectionId: secondId },
          query: openaiTarget,
        }),
        [200],
      );
      expect(impact.body).toStrictEqual({
        connectionId: secondId,
        explicitSelectionCount: 1,
        hasSibling: true,
      });

      const deletedSecond = await accept(
        connectorAccountsApi.delete({
          headers: signIn(actor.userId, orgId),
          params: { connectionId: secondId },
          body: { target: openaiTarget },
        }),
        [200],
      );
      expect(deletedSecond.body).toStrictEqual({
        deletedConnectionId: secondId,
        resolvedSelectionCount: 1,
        promotedDefaultConnectionId: null,
      });

      const [repairedSelected, repairedImpact] = await Promise.all([
        accept(
          runConnectorAccountsApi.list({
            headers: tokenHeaders,
            query: {},
          }),
          [200],
        ),
        accept(
          connectorAccountsApi.deletionImpact({
            headers: signIn(actor.userId, orgId),
            params: { connectionId: firstId },
            query: openaiTarget,
          }),
          [200],
        ),
      ]);
      expect(repairedSelected.body.accounts).toStrictEqual([
        expect.objectContaining({
          target: openaiTarget,
          connectionId: firstId,
          enabled: true,
          isCurrent: true,
          isDefault: true,
        }),
      ]);
      expect(repairedImpact.body).toStrictEqual({
        connectionId: firstId,
        explicitSelectionCount: 1,
        hasSibling: false,
      });

      const deletedFirst = await accept(
        connectorAccountsApi.delete({
          headers: signIn(actor.userId, orgId),
          params: { connectionId: firstId },
          body: { target: openaiTarget },
        }),
        [200],
      );
      expect(deletedFirst.body).toStrictEqual({
        deletedConnectionId: firstId,
        resolvedSelectionCount: 1,
        promotedDefaultConnectionId: null,
      });

      const [clearedSelected, replayed] = await Promise.all([
        accept(
          runConnectorAccountsApi.list({
            headers: tokenHeaders,
            query: {},
          }),
          [200],
        ),
        accept(
          runThreadsApi.create({
            headers: tokenHeaders,
            body: { clientThreadId: unselectedChat.body.id, model: null },
          }),
          [201],
        ),
      ]);
      expect(clearedSelected.body.accounts).toStrictEqual([]);
      expect(replayed.body).toStrictEqual(unselectedChat.body);
      await expect(
        createdEventsFor(tokenHeaders, unselectedChat.body.id),
      ).resolves.toHaveLength(1);
    },
  );

  it(
    "chat-threads-create-007 (1/4) selects an owned built-in account, rejects foreign or mismatched targets, and publishes detail changes on reselect",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const member = bdd.user();
      const orgId = requireOrgId(member);
      const otherMember = bdd.user({ orgId });
      const memberRun = await runCredentials.forActor(member);
      const tokenHeaders = bearerHeaders(memberRun.token);
      const threadId = memberRun.threadId;
      const memberConnectionId = await connectOpenAiAccount(
        signIn(member.userId, orgId),
        "Member OpenAI",
      );
      const otherConnectionId = await connectOpenAiAccount(
        signIn(otherMember.userId, orgId),
        "Other OpenAI",
      );

      await accept(
        runConnectorAccountsApi.select({
          headers: tokenHeaders,
          body: { target: openaiTarget, connectionId: memberConnectionId },
        }),
        [200],
      );
      const readBack = await accept(
        runConnectorAccountsApi.list({
          headers: tokenHeaders,
          query: {},
        }),
        [200],
      );
      expect(readBack.body.chatThreadId).toBe(threadId);
      expect(readBack.body.accounts).toStrictEqual([
        expect.objectContaining({
          target: openaiTarget,
          connectionId: memberConnectionId,
          enabled: true,
          isCurrent: true,
        }),
      ]);

      await accept(
        runConnectorAccountsApi.select({
          headers: tokenHeaders,
          body: { target: openaiTarget, connectionId: otherConnectionId },
        }),
        [400],
      );

      await flushWaitUntilForTest();
      context.mocks.ably.channelGet.mockClear();
      context.mocks.ably.publish.mockClear();
      const reselected = await accept(
        runConnectorAccountsApi.select({
          headers: tokenHeaders,
          body: { target: openaiTarget, connectionId: memberConnectionId },
        }),
        [200],
      );
      expect(reselected.body).toStrictEqual({
        target: openaiTarget,
        connectionId: memberConnectionId,
      });
      await flushWaitUntilForTest();
      expect(
        channelsPublishedTo(
          context.mocks,
          `chatThreadDetailChanged:${threadId}`,
        ),
      ).toStrictEqual([`user-org:${member.userId}:${member.orgId}:member`]);

      await accept(
        runConnectorAccountsApi.select({
          headers: tokenHeaders,
          body: {
            target: { kind: "builtin", connectorSlug: "github" },
            connectionId: memberConnectionId,
          },
        }),
        [400],
      );
    },
  );

  it(
    "chat-threads-create-007 (2/4) leaves no selection when reselecting an account concurrently with deletion",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const member = createBddApi(context).user();
      const orgId = requireOrgId(member);
      const memberRun = await runCredentials.forActor(member);
      const tokenHeaders = bearerHeaders(memberRun.token);
      const memberConnectionId = await connectOpenAiAccount(
        signIn(member.userId, orgId),
        "Member OpenAI",
      );
      const selection = {
        target: openaiTarget,
        connectionId: memberConnectionId,
      };
      const select = () => {
        return runConnectorAccountsApi.select({
          headers: tokenHeaders,
          body: selection,
        });
      };
      await accept(select(), [200]);

      async function reselectDuringDeletion() {
        // A single request often finishes before deletion reaches the account.
        for (let i = 0; i < 4; i++) {
          const result = await accept(select(), [200, 400]);
          if (result.status === 400) {
            expect(result.body.error).toStrictEqual({
              code: "BAD_REQUEST",
              message:
                "Account is unavailable or not allowed in this Chat; request owner approval first",
            });
            return;
          }
          expect(result.body).toStrictEqual(selection);
        }
      }

      const memberSessionHeaders = signIn(member.userId, orgId);
      const [racedDelete] = await Promise.all([
        accept(
          connectorAccountsApi.delete({
            headers: memberSessionHeaders,
            params: { connectionId: memberConnectionId },
            body: { target: openaiTarget },
          }),
          [200],
        ),
        reselectDuringDeletion(),
      ]);
      expect(racedDelete.body.deletedConnectionId).toBe(memberConnectionId);

      const afterRace = await accept(
        runConnectorAccountsApi.list({
          headers: tokenHeaders,
          query: {},
        }),
        [200],
      );
      expect(afterRace.body.accounts).toStrictEqual([]);
    },
  );

  it(
    "chat-threads-create-007 (3/4) hides thread connector selections from another organization member's run token",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const runs = createRunsApi(context);
      const member = bdd.user();
      const orgId = requireOrgId(member);
      const otherMember = bdd.user({ orgId });
      bdd.acceptStorageWrites();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      await runs.grantProEntitlement(member);

      const memberRun = await runCredentials.forActor(member);
      const otherRun = await runCredentials.forActor(otherMember);
      const memberTokenHeaders = bearerHeaders(memberRun.token);
      const otherTokenHeaders = bearerHeaders(otherRun.token);
      const connectionId = await connectOpenAiAccount(
        signIn(member.userId, orgId),
        "Member OpenAI",
      );
      await accept(
        runConnectorAccountsApi.select({
          headers: memberTokenHeaders,
          body: { target: openaiTarget, connectionId },
        }),
        [200],
      );

      const [foreignInventory, foreignSelect] = await Promise.all([
        accept(
          runConnectorAccountsApi.list({
            headers: otherTokenHeaders,
            query: {},
          }),
          [200],
        ),
        accept(
          runConnectorAccountsApi.select({
            headers: otherTokenHeaders,
            body: { target: openaiTarget, connectionId },
          }),
          [400],
        ),
      ]);
      expect(foreignInventory.body.chatThreadId).toBe(otherRun.threadId);
      expect(foreignInventory.body.chatThreadId).not.toBe(memberRun.threadId);
      expect(foreignInventory.body.accounts).toStrictEqual([]);
      expect(foreignSelect.body.error.code).toBe("BAD_REQUEST");
    },
  );

  it(
    "chat-threads-create-007 (4/4) hides thread connector selections from the member's run token in another organization",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const member = bdd.user();
      const orgId = requireOrgId(member);
      const secondOrgMember = bdd.user({ userId: member.userId });
      const memberRun = await runCredentials.forActor(member);
      const secondOrgRun = await runCredentials.forActor(secondOrgMember);
      const memberTokenHeaders = bearerHeaders(memberRun.token);
      const secondOrgTokenHeaders = bearerHeaders(secondOrgRun.token);
      const connectionId = await connectOpenAiAccount(
        signIn(member.userId, orgId),
        "Member OpenAI",
      );
      await accept(
        runConnectorAccountsApi.select({
          headers: memberTokenHeaders,
          body: { target: openaiTarget, connectionId },
        }),
        [200],
      );

      const [foreignInventory, foreignSelect] = await Promise.all([
        accept(
          runConnectorAccountsApi.list({
            headers: secondOrgTokenHeaders,
            query: {},
          }),
          [200],
        ),
        accept(
          runConnectorAccountsApi.select({
            headers: secondOrgTokenHeaders,
            body: { target: openaiTarget, connectionId },
          }),
          [400],
        ),
      ]);
      expect(foreignInventory.body.chatThreadId).toBe(secondOrgRun.threadId);
      expect(foreignInventory.body.chatThreadId).not.toBe(memberRun.threadId);
      expect(foreignInventory.body.accounts).toStrictEqual([]);
      expect(foreignSelect.body.error.code).toBe("BAD_REQUEST");
    },
  );

  it(
    "chat-threads-create-013 creates a titled thread with an Okou run token carrying chat-thread:write",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user();
      const tokenHeaders = bearerHeaders(await runCredentials.okouToken(actor));
      await createRunsApi(context).ensurePersonalSubscriptionModel(actor, {
        model: "claude-sonnet-5-5",
      });

      const created = await accept(
        runThreadsApi.create({
          headers: tokenHeaders,
          body: {
            title: "Deep dive on P2",
            model: "claude-opus-5-5",
          },
        }),
        [201],
      );
      expect(created.body).toStrictEqual({
        id: expect.any(String),
        title: "Deep dive on P2",
        createdAt: expect.any(String),
        selectedModel: "claude-opus-5-5",
        serviceTier: null,
      });

      const metadata = await accept(
        metadataApi.get({
          headers: tokenHeaders,
          params: { id: created.body.id },
        }),
        [200],
      );
      expect(metadata.body).toStrictEqual({
        id: created.body.id,
        title: "Deep dive on P2",
        selectedModel: "claude-opus-5-5",
        modelSettings: {},
        serviceTier: null,
        pinnedAt: null,
        archived: false,
        hidden: false,
        muted: false,
        workspace: null,
        computerUseHostId: null,
        cloudBrowserEnabled: true,
      });
    },
  );

  it(
    "chat-threads-create-016 uses the workspace default when the request omits a model",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user();
      const tokenHeaders = bearerHeaders(await runCredentials.okouToken(actor));
      await createRunsApi(context).ensurePersonalSubscriptionModel(actor, {
        model: "claude-sonnet-5-5",
      });

      const created = await accept(
        runThreadsApi.create({
          headers: tokenHeaders,
          body: { title: "No model anywhere" },
        }),
        [201],
      );
      expect(created.body.title).toBe("No model anywhere");
      expect(created.body.selectedModel).toBe("claude-sonnet-5-5");
      expect(created.body.serviceTier).toBeNull();
    },
  );

  it(
    "chat-threads-create-017 publishes one event for concurrent creates and a later replay",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user();
      const tokenHeaders = bearerHeaders(await runCredentials.okouToken(actor));
      await createRunsApi(context).ensurePersonalSubscriptionModel(actor);

      const clientThreadId = randomUUID();
      const eventId = randomUUID();
      const requestBody = {
        clientThreadId,
        eventId,
        title: "Duplicate delivery",
        model: "claude-opus-5-5",
      };

      const deliver = () => {
        return accept(
          runThreadsApi.create({ headers: tokenHeaders, body: requestBody }),
          [201],
        );
      };
      const [first, second] = await Promise.all([deliver(), deliver()]);
      const replay = await deliver();

      expect(first.body.id).toBe(clientThreadId);
      expect(second.body).toStrictEqual(first.body);
      expect(replay.body).toStrictEqual(first.body);
      const createdEvents = await createdEventsFor(
        tokenHeaders,
        clientThreadId,
      );
      expect(createdEvents).toHaveLength(1);
      expect(createdEvents[0]?.id).toBe(eventId);
    },
  );
});
