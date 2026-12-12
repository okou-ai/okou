import { randomUUID } from "node:crypto";
import {
  chatThreadArchiveContract,
  chatThreadModelSelectionContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { chatThreadArchiveAndMuteRoutes } from "../chat-threads-archive-and-mute";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { chatThreadModelSelectionRoutes } from "../chat-threads-model-selection";
import { userPreferencesRoutes } from "../user-preferences";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import type { ApiTestUser } from "./helpers/api-bdd";

const context = testContext();
const chat = createChatFilesBddApi(context);

function initialMetadata() {
  return {
    title: "Launch plan",
    selectedModel: "auto",
    modelSettings: {},
    serviceTier: null,
    pinnedAt: null,
    archived: false,
    hidden: false,
    muted: false,
    workspace: null,
    computerUseHostId: null,
    cloudBrowserEnabled: true,
  };
}

function memberSession(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function runWithThreadAccess(title: string) {
  const owner = await publicChatActor(context);
  const preferences = setupApp({ context, routes: userPreferencesRoutes })(
    userPreferencesContract,
  );
  await accept(
    preferences.update({
      headers: memberSession(owner.actor),
      body: { cloudBrowserEnabledByDefault: true },
    }),
    [200],
  );
  const current = await owner.sendChatRun(owner.actor, {
    prompt: "Prepare the launch briefing",
  });
  const execution = await owner.executionInput(current.runId);
  const { id } = await chat.createThread(owner.actor, { title, model: null });
  const authorization = `Bearer ${okouTokenFromExecution(execution)}`;
  return {
    id,
    actor: owner.actor,
    headers: { authorization },
    metadata() {
      return chat.requestReadThreadMetadataWithBearer(authorization, id, [200]);
    },
  };
}

test(
  "chat-threads-get-002 a running workspace assistant can read a new thread's metadata",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const thread = await runWithThreadAccess(initialMetadata().title);
    const received = await thread.metadata();
    expect(received.body).toStrictEqual({
      ...initialMetadata(),
      id: thread.id,
    });
  },
);

test(
  "chat-threads-archive-001 a running workspace assistant can archive and restore a thread",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const title = "✅ Launch plan";
    const thread = await runWithThreadAccess(title);
    const client = setupApp({
      context,
      routes: chatThreadArchiveAndMuteRoutes,
    })(chatThreadArchiveContract);
    const archiveId = randomUUID();
    const restoreId = randomUUID();
    const params = { id: thread.id };
    const archive = {
      headers: thread.headers,
      params,
      query: { eventId: archiveId },
    };
    const before = await thread.metadata();
    expect(before.body).toMatchObject({ title, archived: false });
    await accept(client.archive(archive), [204]);
    await accept(client.archive(archive), [204]);
    const archived = await thread.metadata();
    expect(archived.body).toMatchObject({ title, archived: true });
    await accept(
      client.unarchive({
        headers: thread.headers,
        params,
        query: { eventId: restoreId },
      }),
      [204],
    );
    const restored = await thread.metadata();
    expect(restored.body).toMatchObject({ title, archived: false });
    const feed = await chat.requestThreadEvents(thread.actor, {}, [200]);
    if (feed.status !== 200) {
      throw new Error("Expected the owning thread lifecycle feed");
    }
    const events = feed.body.events.filter((event) => {
      return (
        event.chatThreadId === thread.id &&
        (event.kind === "archived" || event.kind === "unarchived")
      );
    });
    expect(events).toStrictEqual([
      expect.objectContaining({ id: archiveId, kind: "archived" }),
      expect.objectContaining({ id: restoreId, kind: "unarchived" }),
    ]);
  },
);

test(
  "chat-threads-model-selection-012 a running workspace assistant can select Sonnet in an owned thread",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const current = await owner.sendChatRun(owner.actor, {
      prompt: "Review the launch model options",
    });
    const execution = await owner.executionInput(current.runId);
    const { id } = await chat.createThread(owner.actor, {
      title: initialMetadata().title,
      model: null,
    });
    const authorization = `Bearer ${okouTokenFromExecution(execution)}`;
    const client = setupApp({
      context,
      routes: chatThreadModelSelectionRoutes,
    })(chatThreadModelSelectionContract);
    await accept(
      client.update({
        headers: { authorization },
        params: { id },
        body: { model: "claude-sonnet-5-5" },
      }),
      [204],
    );
    const received = await chat.requestReadThreadMetadataWithBearer(
      authorization,
      id,
      [200],
    );
    expect(received).toMatchObject({
      status: 200,
      body: { ...initialMetadata(), id, selectedModel: "claude-sonnet-5-5" },
    });
  },
);

test(
  "chat-threads-create-015 a running workspace assistant inherits priority and can request standard",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const auth = createAuthDeviceApiActions(context);
    mockCodexDeviceAuthProvider();
    const started = await auth.requestCodexStart(
      owner.actor,
      "personal",
      [200],
      {
        mode: "add",
      },
    );
    if (started.status !== 200) {
      throw new Error("Expected an authorized Codex device flow");
    }
    await auth.requestCodexComplete(
      owner.actor,
      started.body.sessionToken,
      [200],
    );
    const model = "gpt-6-sol";
    await createBddIntegrationApi(context).updateUserModelPreference(
      owner.actor,
      model,
      "priority",
    );
    const client = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const source = await accept(
      client.create({
        headers: memberSession(owner.actor),
        body: { title: "Release planning", model, serviceTier: "priority" },
      }),
      [201],
    );
    expect(source.body.serviceTier).toBe("priority");
    const current = await owner.sendChatRun(owner.actor, {
      prompt: "Create the release planning threads",
      threadId: source.body.id,
    });
    const execution = await owner.executionInput(current.runId);
    expect(executionEnvironment(execution)).toMatchObject({
      OPENAI_MODEL: model,
      OKOU_CODEX_SERVICE_TIER: "fast",
    });
    const authorization = `Bearer ${okouTokenFromExecution(execution)}`;
    for (const serviceTier of ["priority", null] as const) {
      const created = await accept(
        client.create({
          headers: { authorization },
          body: {
            title: serviceTier === null ? "Standard planning" : "Fast planning",
            ...(serviceTier === null ? { serviceTier } : {}),
          },
        }),
        [201],
      );
      const visible = await chat.requestReadThreadMetadataWithBearer(
        authorization,
        created.body.id,
        [200],
      );
      expect(created.body).toMatchObject({ selectedModel: model, serviceTier });
      expect(visible.body).toMatchObject({
        id: created.body.id,
        selectedModel: model,
        serviceTier,
      });
    }
  },
);
