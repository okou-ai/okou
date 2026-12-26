import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import {
  chatEventsContract,
  type ProjectFirstInput,
  type ProjectFirstInputDestination,
} from "@okouai/api-contracts/contracts/chat-event-send";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { computerUseWorkspacesChangedEvent } from "@okouai/api-contracts/contracts/realtime";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { testContext, accept } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { chatEventsRoutes } from "../chat-events";
import { projectRoutes } from "../projects";
import { chatThreadRoutes } from "../chat-threads";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { countPublishedTo } from "./helpers/realtime-publications";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import {
  installS3Fixture,
  uploadTemplateFile,
} from "./helpers/template-publish-fixture";

const context = testContext();

/** The stored first input carries the member's (unset) presentation preference. */
function storedFirstInput(userMessage: ProjectFirstInput["userMessage"]) {
  return {
    ...userMessage,
    parts: [
      ...userMessage.parts,
      presentationPreferenceContextPart({ format: null }),
    ],
  };
}
const { bdd, chat, entitledNativeChatActor, sessionHeaders } =
  createChatEventsFixture(context);

function operation(timestamp = now()) {
  return createProjectOperationId(timestamp, randomUUID());
}

function projectClient() {
  return setupApp({ context, routes: projectRoutes })(projectsContract);
}

function chatSendClient() {
  return setupApp({ context, routes: chatEventsRoutes })(chatEventsContract);
}

function firstInput(actor: ApiTestUser, body: ProjectFirstInput) {
  return chatSendClient().send({ headers: sessionHeaders(actor), body });
}

function submission(
  destination: ProjectFirstInputDestination = {
    kind: "new_project",
    projectId: operation(),
    name: "Customer research",
  },
): ProjectFirstInput {
  const prompt = "Summarize the customer interviews";
  return {
    clientThreadId: operation(),
    clientEventId: randomUUID(),
    chatThreadEventId: randomUUID(),
    destination,
    prompt,
    model: "claude-fable-5-1",
    hasTextContent: true,
    userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
  };
}

async function createProject(actor: ApiTestUser, name: string) {
  const id = operation();
  return (
    await accept(
      projectClient().create({
        headers: sessionHeaders(actor),
        body: { id, eventId: id, name },
      }),
      [201],
    )
  ).body;
}

async function projectEvents(actor: ApiTestUser) {
  return (
    await accept(
      projectClient().events({
        headers: sessionHeaders(actor),
        query: { sinceSeqId: 0 },
      }),
      [200],
    )
  ).body.events;
}

async function threadCreationEvents(actor: ApiTestUser) {
  const client = setupApp({ context, routes: chatThreadRoutes })(
    chatThreadsContract,
  );
  const { body } = await accept(
    client.events({ headers: sessionHeaders(actor), query: {} }),
    [200],
  );
  return body.events.filter((event) => {
    return event.kind === "created";
  });
}

async function preparedActor() {
  const { actor } = await entitledNativeChatActor();
  return { actor, priorThreads: await threadCreationEvents(actor) };
}

test("pf-294 keeps each first prompt in its chosen Project or ungrouped Chat across replay", async () => {
  const actor = bdd.user();
  const priorThreads = await threadCreationEvents(actor);
  const project = await createProject(actor, "Research");
  const outside = submission({ kind: "outside" });
  const inside = submission({ kind: "project", projectId: project.id });
  const createdOutside = await accept(firstInput(actor, outside), [201]);
  const createdInside = await accept(firstInput(actor, inside), [201]);
  expect(createdOutside.body.threadId).toBe(outside.clientThreadId);
  expect(createdInside.body.threadId).toBe(inside.clientThreadId);
  await Promise.all([
    expect(accept(firstInput(actor, outside), [201])).resolves.toMatchObject({
      body: createdOutside.body,
    }),
    expect(accept(firstInput(actor, inside), [201])).resolves.toMatchObject({
      body: createdInside.body,
    }),
  ]);
  await expect(threadCreationEvents(actor)).resolves.toStrictEqual([
    ...priorThreads,
    expect.objectContaining({
      id: outside.chatThreadEventId,
      chatThreadId: outside.clientThreadId,
      projectId: null,
    }),
    expect.objectContaining({
      id: inside.chatThreadEventId,
      chatThreadId: inside.clientThreadId,
      projectId: project.id,
    }),
  ]);
  await expect(projectEvents(actor)).resolves.toHaveLength(1);
  const [outsideEvents, insideEvents] = await Promise.all([
    chat.listThreadEvents(actor, outside.clientThreadId),
    chat.listThreadEvents(actor, inside.clientThreadId),
  ]);
  for (const [page, input] of [
    [outsideEvents, outside],
    [insideEvents, inside],
  ] as const) {
    expect(
      page.events.filter(({ eventType }) => {
        return eventType === "input.prompt";
      }),
    ).toStrictEqual([
      expect.objectContaining({
        id: input.clientEventId,
        userMessage: storedFirstInput(input.userMessage),
      }),
    ]);
  }
});

test(
  "pf-335 sends the first Project input with its explicit model without changing the member default for sibling Chats",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const headers = sessionHeaders(actor);
    const preferences = setupApp({
      context,
      routes: userModelPreferenceRoutes,
    })(userModelPreferenceContract);
    await accept(
      preferences.update({
        headers,
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    const prior = await accept(preferences.get({ headers }), [200]);
    const projectId = operation();
    const request: ProjectFirstInput = {
      ...submission({
        kind: "new_project",
        projectId,
        name: "Customer research",
      }),
      runOptions: { reasoningEffort: "high" },
    };
    const first = await owner.run(() => {
      return accept(firstInput(actor, request), [201]);
    });
    const runs = createRunsApi(context);
    const execution = await owner.run(() => {
      return runs.nextReceivedExecution(owner.runnerGroup);
    });
    const runId = execution.runId;
    owner.rememberExecution(runId, execution.sandboxToken);
    expect(execution.prompt).toBe(request.prompt);
    const sibling = await chat.createThread(actor, { projectId });
    const [firstChat, siblingChat, current, creations] = await Promise.all([
      chat.readThreadMetadata(actor, first.body.threadId),
      chat.readThreadMetadata(actor, sibling.id),
      accept(preferences.get({ headers }), [200]),
      threadCreationEvents(actor),
    ]);
    expect(firstChat).toMatchObject({
      selectedModel: "claude-fable-5-1",
      modelSettings: { "claude-fable-5-1": { effort: "high" } },
    });
    expect(siblingChat).toMatchObject({
      selectedModel: "auto",
      modelSettings: {},
    });
    expect(creations).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          projectId,
          chatThreadId: first.body.threadId,
        }),
        expect.objectContaining({ projectId, chatThreadId: sibling.id }),
      ]),
    );
    expect(current.body).toStrictEqual(prior.body);
    expect(execution).toMatchObject({
      cliAgentType: "claude-code",
      environment: expect.objectContaining({
        ANTHROPIC_MODEL: "claude-fable-5-1",
      }),
      secretConnectorMap: expect.objectContaining({
        CLAUDE_CODE_OAUTH_TOKEN: "claude-code-oauth-token",
      }),
    });
  },
);

test("the first run can discover the chosen project folder and only the original binding replays", async () => {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const computers = createComputerUseBddApi(context);
  const host = await computers.startComputerUseHost(actor);
  const project = {
    kind: "new_project" as const,
    projectId: operation(),
    name: "Design",
  };
  const folder = {
    connectionId: host.hostId,
    path: "/Users/alex/Design + 设计",
  };
  const request = submission({ ...project, ...folder });
  const first = await owner.run(() => {
    return accept(firstInput(actor, request), [201]);
  });
  const refresh = {
    channel: host.v3Channel,
    topic: computerUseWorkspacesChangedEvent,
  };
  expect(countPublishedTo(context.mocks, refresh)).toBe(1);
  const runs = createRunsApi(context);
  const execution = await owner.run(() => {
    return runs.nextReceivedExecution(owner.runnerGroup);
  });
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  expect(execution.prompt).toContain(
    `okou project get ${project.projectId} --json`,
  );
  const saved = await accept(
    projectClient().get({
      headers: sessionHeaders(actor),
      params: { id: project.projectId },
    }),
    [200],
  );
  expect(saved.body).toMatchObject(folder);
  const replay = await accept(firstInput(actor, request), [201]);
  expect(replay.body.threadId).toBe(first.body.threadId);
  for (const destination of [
    project,
    { ...project, ...folder, path: "/Users/alex/Other" },
  ]) {
    await accept(firstInput(actor, { ...request, destination }), [409]);
  }
  await expect(projectEvents(actor)).resolves.toMatchObject([
    { projectId: project.projectId, ...folder },
  ]);
  expect(countPublishedTo(context.mocks, refresh)).toBe(1);
});

test("a malformed binding or inaccessible computer leaves the first input unsubmitted", async () => {
  const actor = bdd.user();
  const priorThreads = await threadCreationEvents(actor);
  const host = await createComputerUseBddApi(context).startComputerUseHost(
    bdd.user({ orgId: actor.orgId }),
  );
  const project = {
    kind: "new_project" as const,
    projectId: operation(),
    name: "Private",
  };
  const request = submission(project);
  const connectionId = host.hostId;
  const path = "/private";
  for (const binding of [
    { connectionId },
    { path },
    { connectionId, path: "bad\npath" },
  ]) {
    await accept(
      firstInput(actor, {
        ...request,
        destination: { ...project, ...binding },
      }),
      [400],
    );
  }
  const denied = await accept(
    firstInput(actor, {
      ...request,
      destination: { ...project, connectionId, path },
    }),
    [404],
  );
  expect(denied.body.error.code).toBe("PROJECT_DESTINATION_UNAVAILABLE");
  await expect(projectEvents(actor)).resolves.toStrictEqual([]);
  await expect(threadCreationEvents(actor)).resolves.toStrictEqual(
    priorThreads,
  );
  await chat.requestReadThread(actor, request.clientThreadId, [404]);
});

test("pf-295 publishes one named Project and one attachment-bearing first message during concurrent replay", async () => {
  const actor = bdd.user();
  const previous = await createProject(actor, "Earlier Project");
  const projectId = operation();
  const request = submission({
    kind: "new_project",
    projectId,
    name: "Interviews",
  });
  request.userMessage.parts.push({
    type: "project",
    projectId: previous.id,
    nameSnapshot: previous.name,
  });
  const storage = installS3Fixture(context);
  const file = { filename: "interviews.txt", contentType: "text/plain" };
  const fileId = await uploadTemplateFile(
    context,
    actor,
    storage,
    file,
    Buffer.from("Interview notes"),
  );
  request.userMessage.parts.push({
    type: "file",
    fileId,
    filenameSnapshot: file.filename,
    contentType: file.contentType,
  });

  const [first, retry] = await Promise.all([
    accept(firstInput(actor, request), [201]),
    accept(firstInput(actor, request), [201]),
  ]);
  expect(retry.body).toStrictEqual(first.body);
  const [projects, feed, chats, grouped, activity] = await Promise.all([
    accept(projectClient().list({ headers: sessionHeaders(actor) }), [200]),
    projectEvents(actor),
    threadCreationEvents(actor),
    accept(
      projectClient().threads({
        headers: sessionHeaders(actor),
        params: { id: projectId },
        query: { limit: 100, archived: "all" },
      }),
      [200],
    ),
    chat.listThreadEvents(actor, request.clientThreadId),
  ]);
  expect(
    projects.body.projects.map(({ id }) => {
      return id;
    }),
  ).toStrictEqual([previous.id, projectId]);
  expect(feed).toStrictEqual([
    expect.objectContaining({ id: previous.id, seqId: 1, kind: "created" }),
    expect.objectContaining({
      id: projectId,
      projectId,
      seqId: 2,
      kind: "created",
      name: "Interviews",
      sortOrder: projects.body.projects[1]?.sortOrder,
    }),
  ]);
  expect(chats).toStrictEqual([
    expect.objectContaining({
      id: request.chatThreadEventId,
      chatThreadId: request.clientThreadId,
      projectId,
    }),
  ]);
  expect(grouped.body.threads).toStrictEqual([
    expect.objectContaining({ id: request.clientThreadId }),
  ]);
  expect(
    activity.events.filter(({ eventType }) => {
      return eventType === "input.prompt";
    }),
  ).toStrictEqual([
    expect.objectContaining({
      id: request.clientEventId,
      userMessage: storedFirstInput(request.userMessage),
    }),
  ]);
});

test("pf-296 publishes one ordered Project and the original first Chat when creation races a standalone Project", async () => {
  const actor = bdd.user();
  const request = submission();
  const standaloneId = operation();
  const standalone = {
    id: standaloneId,
    eventId: standaloneId,
    name: "Standalone",
  };
  const [created, sent] = await Promise.all([
    projectClient().create({
      headers: sessionHeaders(actor),
      body: standalone,
    }),
    firstInput(actor, request),
  ]);
  expect([201, 409]).toContain(created.status);
  expect([201, 503]).toContain(sent.status);
  if (sent.status === 503) {
    expect(sent.body.error.code).toBe("PROJECT_ORDER_CHANGED");
    await chat.requestReadThread(actor, request.clientThreadId, [404]);
    await accept(firstInput(actor, request), [201]);
  }
  if (created.status === 409) {
    await accept(
      projectClient().create({
        headers: sessionHeaders(actor),
        body: standalone,
      }),
      [201],
    );
  }
  const events = await projectEvents(actor);
  expect(
    events.map(({ seqId }) => {
      return seqId;
    }),
  ).toStrictEqual([1, 2]);
  expect(
    events
      .map(({ name }) => {
        return name;
      })
      .sort(),
  ).toStrictEqual(["Customer research", "Standalone"]);
  const [projected, threadEvents] = await Promise.all([
    chat.listThreadEvents(actor, request.clientThreadId),
    threadCreationEvents(actor),
  ]);
  expect(threadEvents).toStrictEqual([
    expect.objectContaining({
      id: request.chatThreadEventId,
      chatThreadId: request.clientThreadId,
      projectId: events.find(({ name }) => {
        return name === "Customer research";
      })?.projectId,
    }),
  ]);
  expect(
    projected.events.filter(({ id }) => {
      return id === request.clientEventId;
    }),
  ).toStrictEqual([
    expect.objectContaining({
      userMessage: storedFirstInput(request.userMessage),
    }),
  ]);
});

test("pf-297 replays a moved Chat after Project deletion without restoring the Project or duplicating the prompt", async () => {
  const actor = bdd.user();
  const priorThreads = await threadCreationEvents(actor);
  const projectId = operation();
  const request = submission({
    kind: "new_project",
    projectId,
    name: "Interviews",
  });
  const original = await accept(firstInput(actor, request), [201]);
  await accept(
    projectClient().update({
      headers: sessionHeaders(actor),
      params: { id: projectId },
      body: { eventId: operation(), name: "Renamed" },
    }),
    [200],
  );
  await accept(
    projectClient().membership({
      headers: sessionHeaders(actor),
      params: { id: request.clientThreadId },
      body: { eventId: operation(), projectId: null },
    }),
    [200],
  );
  const moves = [
    { kind: "new_project", projectId, name: "Renamed" },
    { kind: "project", projectId },
    { kind: "outside" },
  ] satisfies ProjectFirstInputDestination[];
  await Promise.all(
    moves.map((destination) => {
      return accept(firstInput(actor, { ...request, destination }), [409]);
    }),
  );
  await accept(
    projectClient().delete({
      headers: sessionHeaders(actor),
      params: { id: projectId },
      body: { eventId: operation() },
    }),
    [204],
  );
  expect((await accept(firstInput(actor, request), [201])).body).toStrictEqual(
    original.body,
  );
  await expect(threadCreationEvents(actor)).resolves.toHaveLength(
    priorThreads.length + 1,
  );
  const [list, activity] = await Promise.all([
    accept(projectClient().list({ headers: sessionHeaders(actor) }), [200]),
    chat.listThreadEvents(actor, request.clientThreadId),
  ]);
  expect(list.body.projects).toStrictEqual([]);
  expect(
    activity.events.filter(({ eventType }) => {
      return eventType === "input.prompt";
    }),
  ).toStrictEqual([
    expect.objectContaining({
      id: request.clientEventId,
      userMessage: storedFirstInput(request.userMessage),
    }),
  ]);
});

async function priorProjectPublication() {
  const actor = bdd.user();
  const existing = await createProject(actor, "Existing research");
  const previous = submission({ kind: "project", projectId: existing.id });
  await accept(firstInput(actor, previous), [201]);
  return { actor, existing, previous };
}

test("pf-298 rolls back a duplicate message or lifecycle ID and accepts the corrected first input", async () => {
  const { actor, existing, previous } = await priorProjectPublication();
  const host =
    await createComputerUseBddApi(context).startComputerUseHost(actor);
  const projectId = operation();
  const corrected = submission({
    kind: "new_project",
    projectId,
    name: "Recovered research",
    connectionId: host.hostId,
    path: "/research",
  });
  const conflicts = [
    { ...corrected, clientEventId: previous.clientEventId },
    { ...corrected, chatThreadEventId: previous.chatThreadEventId },
  ];
  for (const body of conflicts) {
    await accept(firstInput(actor, body), [409]);
  }
  const refresh = {
    channel: host.v3Channel,
    topic: computerUseWorkspacesChangedEvent,
  };
  expect(countPublishedTo(context.mocks, refresh)).toBe(0);
  await chat.requestReadThread(actor, corrected.clientThreadId, [404]);
  await expect(projectEvents(actor)).resolves.toMatchObject([
    { projectId: existing.id, seqId: 1 },
  ]);

  const retry = await accept(firstInput(actor, corrected), [201]);
  expect(retry.body.threadId).toBe(corrected.clientThreadId);
  expect(countPublishedTo(context.mocks, refresh)).toBe(1);
  const [events, created] = await Promise.all([
    projectEvents(actor),
    threadCreationEvents(actor),
  ]);
  expect(events).toMatchObject([
    { projectId: existing.id, seqId: 1 },
    { projectId, seqId: 2 },
  ]);
  expect(created).toMatchObject([
    { id: previous.chatThreadEventId, chatThreadId: previous.clientThreadId },
    {
      id: corrected.chatThreadEventId,
      chatThreadId: corrected.clientThreadId,
      projectId,
    },
  ]);
});

test("pf-298 preserves the published Project and Chat when their identities collide", async () => {
  const { actor, existing, previous } = await priorProjectPublication();
  const conflictingProject = submission({
    kind: "new_project",
    projectId: existing.id,
    name: "Unpublished conflict",
  });
  await accept(
    firstInput(actor, {
      ...submission(),
      clientThreadId: previous.clientThreadId,
    }),
    [409],
  );
  await accept(firstInput(actor, conflictingProject), [409]);
  await chat.requestReadThread(actor, conflictingProject.clientThreadId, [404]);
  const [projects, events, created] = await Promise.all([
    accept(projectClient().list({ headers: sessionHeaders(actor) }), [200]),
    projectEvents(actor),
    threadCreationEvents(actor),
  ]);
  expect(projects.body.projects).toStrictEqual([existing]);
  expect(events).toMatchObject([{ projectId: existing.id, seqId: 1 }]);
  expect(created).toMatchObject([
    {
      id: previous.chatThreadEventId,
      chatThreadId: previous.clientThreadId,
      projectId: existing.id,
    },
  ]);
});

test("pf-299 opens the same first input after restoring its archived Project", async () => {
  const actor = bdd.user();
  const priorThreads = await threadCreationEvents(actor);
  const archived = await createProject(actor, "Archived");
  await accept(
    projectClient().update({
      headers: sessionHeaders(actor),
      params: { id: archived.id },
      body: { eventId: operation(), archived: true },
    }),
    [200],
  );
  const otherUser = bdd.user({ orgId: actor.orgId });
  const otherWorkspace = bdd.user({ userId: actor.userId });
  const foreign = await createProject(otherUser, "Private");
  const elsewhere = await createProject(otherWorkspace, "Other workspace");
  const archivedInput = submission({ kind: "project", projectId: archived.id });
  const unavailable = [
    submission({ kind: "project", projectId: randomUUID() }),
    archivedInput,
    submission({ kind: "project", projectId: foreign.id }),
    submission({ kind: "project", projectId: elsewhere.id }),
  ];
  await Promise.all(
    unavailable.map(async (request) => {
      const { body } = await accept(firstInput(actor, request), [404]);
      expect(body.error.code).toBe("PROJECT_DESTINATION_UNAVAILABLE");
      await chat.requestReadThread(actor, request.clientThreadId, [404]);
    }),
  );
  await expect(threadCreationEvents(actor)).resolves.toStrictEqual(
    priorThreads,
  );
  await accept(
    projectClient().update({
      headers: sessionHeaders(actor),
      params: { id: archived.id },
      body: { eventId: operation(), archived: false },
    }),
    [200],
  );
  const resumed = await accept(firstInput(actor, archivedInput), [201]);
  expect(resumed.body.threadId).toBe(archivedInput.clientThreadId);
  await expect(threadCreationEvents(actor)).resolves.toStrictEqual([
    ...priorThreads,
    expect.objectContaining({
      chatThreadId: archivedInput.clientThreadId,
      projectId: archived.id,
    }),
  ]);
});

test("pf-300 accepts a corrected first input after the member removes a deleted Project reference", async () => {
  const actor = bdd.user();
  const priorThreads = await threadCreationEvents(actor);
  const removed = await createProject(actor, "Discarded");
  const available = await createProject(actor, "Available");
  await accept(
    projectClient().delete({
      headers: sessionHeaders(actor),
      params: { id: removed.id },
      body: { eventId: operation() },
    }),
    [204],
  );

  const surviving = submission({ kind: "project", projectId: available.id });
  for (const [projectId, errorCode] of [
    [removed.id, "PROJECT_DESTINATION_UNAVAILABLE"],
    [available.id, "NOT_FOUND"],
  ] as const) {
    const request =
      projectId === available.id
        ? surviving
        : submission({ kind: "project", projectId });
    request.userMessage.parts.push({
      type: "project",
      projectId: removed.id,
      nameSnapshot: removed.name,
    });
    const { body } = await accept(firstInput(actor, request), [404]);
    expect(body.error.code).toBe(errorCode);
    await chat.requestReadThread(actor, request.clientThreadId, [404]);
  }
  await expect(threadCreationEvents(actor)).resolves.toStrictEqual(
    priorThreads,
  );
  const corrected = {
    ...surviving,
    userMessage: {
      ...surviving.userMessage,
      parts: surviving.userMessage.parts.filter((part) => {
        return part.type !== "project";
      }),
    },
  };
  await accept(firstInput(actor, corrected), [201]);
  const { events } = await chat.listThreadEvents(
    actor,
    surviving.clientThreadId,
  );
  expect(
    events.filter(({ id }) => {
      return id === surviving.clientEventId;
    }),
  ).toStrictEqual([
    expect.objectContaining({
      userMessage: storedFirstInput(corrected.userMessage),
    }),
  ]);
});

test("pf-301 limits first-input submission and replay to the signed-in member while preserving their receipt", async () => {
  const actor = bdd.user();
  const priorThreads = await threadCreationEvents(actor);
  const organization = createAuthOrgBddApi(context);
  organization.mockClerkOrg(actor);
  const { token } = await organization.createCliToken(actor);
  const request = submission({ kind: "outside" });
  const sendWithCliToken = () => {
    return chatSendClient().send({
      headers: { authorization: `Bearer ${token}` },
      body: request,
    });
  };
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  await accept(chatSendClient().send({ headers: {}, body: request }), [401]);
  await accept(sendWithCliToken(), [403]);
  await chat.requestReadThread(actor, request.clientThreadId, [404]);
  const memberReceipt = await accept(firstInput(actor, request), [201]);
  await accept(sendWithCliToken(), [403]);
  await expect(threadCreationEvents(actor)).resolves.toHaveLength(
    priorThreads.length + 1,
  );
  await expect(
    accept(firstInput(actor, request), [201]),
  ).resolves.toMatchObject({
    body: memberReceipt.body,
  });
  const { events } = await chat.listThreadEvents(actor, request.clientThreadId);
  expect(
    events.filter(({ id }) => {
      return id === request.clientEventId;
    }),
  ).toHaveLength(1);
});

test("keeps rejected, unauthorized, expired and malformed submissions free of side effects", async () => {
  const { actor, priorThreads } = await preparedActor();
  const request = submission();
  const client = chatSendClient();
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  await accept(client.send({ headers: {}, body: request }), [401]);
  const rejected = {
    ...request,
    userMessage: {
      version: 1 as const,
      parts: [
        {
          type: "project" as const,
          projectId: randomUUID(),
          nameSnapshot: "Unavailable",
        },
      ],
    },
  };
  const invalidReference = await accept(firstInput(actor, rejected), [404]);
  expect(invalidReference.body.error.code).toBe("NOT_FOUND");
  await accept(
    firstInput(actor, {
      ...request,
      clientThreadId: operation(now() - 7 * 24 * 60 * 60 * 1000),
    }),
    [409],
  );
  for (const malformed of [
    { ...request, threadId: randomUUID() },
    { ...request, revokesEventId: randomUUID() },
    { ...request, clientEventId: undefined },
  ]) {
    await accept(
      client.send({ headers: sessionHeaders(actor), body: malformed }),
      [400],
    );
  }
  await expect(projectEvents(actor)).resolves.toStrictEqual([]);
  await expect(threadCreationEvents(actor)).resolves.toStrictEqual(
    priorThreads,
  );
  await chat.requestReadThread(actor, request.clientThreadId, [404]);
});

test(
  "projects-006 creates and reads a member-owned Project with the issued Run credential",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const active = await owner.sendChatRun(owner.actor, {
      prompt: "Open a Project for the release notes",
    });
    const execution = await owner.executionInput(active.runId);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const id = operation();
    const name = "Release notes";
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const created = await accept(
      projectClient().create({
        headers,
        body: { id, eventId: id, name },
      }),
      [201],
    );
    expect(created.body).toMatchObject({ id, name });
    const read = await accept(
      projectClient().get({ headers, params: { id } }),
      [200],
    );
    expect(read.body).toStrictEqual(created.body);
  },
);
