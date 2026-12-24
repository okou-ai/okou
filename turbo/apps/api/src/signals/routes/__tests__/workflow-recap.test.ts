import { http } from "msw";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { server } from "../../../mocks/server";
import { sharedThreadRoutes } from "../shared-threads";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { randomUUID } from "node:crypto";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { readWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import { beforeEach, expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { createDeferredPromise } from "../../utils";
import { workflowsRoutes } from "../workflows";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { installWorkflowStorageHttp } from "./helpers/workflow-storage-http";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const app = setupApp({ context, routes: workflowsRoutes });
const collection = app(workflowsCollectionContract);
const details = app(workflowsDetailContract);
const fixture = createChatEventsFixture(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const recap = Object.freeze({
  icon: "mail",
  steps: [{ title: "Review requests", connectors: ["gmail"] }],
  outputs: ["Drafts"],
  mermaid: "flowchart TD\n  A[Review requests] --> B[Drafts]",
});
const revised = Object.freeze({
  ...recap,
  steps: [...recap.steps, { title: "Ask for approval" }],
  mermaid:
    "flowchart TD\n  A[Review requests] --> B[Ask for approval] --> C[Drafts]",
});

beforeEach(() => {
  installWorkflowStorageHttp(context);
});

async function listCards(actor: ApiTestUser, threadId: string) {
  const history = await fixture.chat.listThreadEvents(actor, threadId);
  return history.events.flatMap((event) => {
    const card =
      event.eventType === "output.message" && event.content
        ? readWorkflowRecap(event.content)
        : null;
    return card ? [{ runId: event.runId, ...card }] : [];
  });
}

test("workflow-recap-001 saves both views in a single message and keeps historical cards immutable", async () => {
  const { actor } = await fixture.entitledChatActor();
  createRouteMocks(context).clerk.session(actor.userId, requireOrgId(actor));
  const first = await fixture.sendChatRun(actor, {
    prompt: "Save the review flow",
  });
  const execution = await fixture.api.executionInput(first.runId);
  const agent = {
    authorization: "Bearer " + okouTokenFromExecution(execution),
  };
  const body = {
    name: "review-flow",
    instruction: "Review incoming requests",
    chatThreadId: first.threadId,
    recap,
    recapOperationId: randomUUID(),
  };
  const created = await accept(
    collection.create({ headers: agent, body }),
    [201],
  );
  const params = { workflowId: created.body.id };
  await accept(collection.create({ headers: agent, body }), [409]);
  await expect(listCards(actor, first.threadId)).resolves.toStrictEqual([
    {
      runId: first.runId,
      version: 1,
      workflowId: params.workflowId,
      name: body.name,
      displayName: null,
      recap,
    },
  ]);
  const original = (
    await fixture.chat.listThreadEvents(actor, first.threadId)
  ).events.find((event) => {
    return event.eventType === "output.message";
  });
  if (!original) {
    throw new Error("Missing workflow recap");
  }
  const shares = setupApp({ context, routes: sharedThreadRoutes })(
    sharedThreadsContract,
  );
  const share = await accept(
    shares.create({
      headers,
      params: { threadId: first.threadId },
      body: { eventIds: [original.id] },
    }),
    [201],
  );
  await fixture.completeChatRunOk(first.runId, {
    authorization: "Bearer " + execution.sandboxToken,
  });
  const second = await fixture.sendChatRun(actor, { prompt: "Add approval" });
  const next = await fixture.api.executionInput(second.runId);
  const editor = { authorization: "Bearer " + okouTokenFromExecution(next) };
  const update = {
    instruction: "Ask for approval before sending",
    recap: revised,
    recapOperationId: randomUUID(),
  };
  await accept(
    details.update({ params, headers: editor, body: update }),
    [200],
  );
  await accept(
    details.update({ params, headers: editor, body: update }),
    [200],
  );
  const renamed = await accept(
    details.update({
      params,
      headers: editor,
      body: { displayName: "New title" },
    }),
    [200],
  );
  expect(renamed.body.recap).toStrictEqual(revised);
  await expect(listCards(actor, second.threadId)).resolves.toMatchObject([
    { name: body.name, recap: revised },
  ]);
  const manual = {
    steps: [{ title: "Changed privately" }],
    outputs: [],
    mermaid: "flowchart TD\n  A[Changed privately]",
  };
  server.use(
    http.post(OPENROUTER_URL, () => {
      return openRouterTextResponse(JSON.stringify(manual));
    }),
  );
  const changed = await accept(
    details.update({
      params,
      headers,
      body: { instruction: "Changed privately" },
    }),
    [200],
  );
  expect(changed.body.recap).toStrictEqual(manual);
  await expect(listCards(actor, first.threadId)).resolves.toMatchObject([
    { recap },
  ]);
  await expect(listCards(actor, second.threadId)).resolves.toMatchObject([
    { recap: revised },
  ]);
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  const shared = await accept(
    shares.get({ headers: {}, params: { id: share.body.id } }),
    [200],
  );
  expect(shared.body.messages).toHaveLength(1);
  expect(
    readWorkflowRecap(shared.body.messages[0]?.content ?? ""),
  ).toStrictEqual({ version: 1, name: body.name, displayName: null, recap });
});

test("workflow-recap-002 refreshes from saved files and instructions only for authorized content changes", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const created = await accept(
    collection.create({
      headers,
      body: {
        name: "requests",
        visibility: "public",
        instruction: "Review",
        recap,
      },
    }),
    [201],
  );
  const params = { workflowId: created.body.id };
  const saved = await accept(details.get({ params, headers }), [200]);
  expect(saved.body.recap).toStrictEqual(recap);
  const copied = await accept(
    details.copy({ headers, params, body: {} }),
    [201],
  );
  const copyParams = { workflowId: copied.body.id };
  const viewer = { userId: "user_" + randomUUID(), orgId: owner.orgId };
  createRouteMocks(context).clerk.session(viewer.userId, viewer.orgId);
  const files = [{ path: "step.md", content: "Ask for approval" }];
  const inputs: unknown[] = [];
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const { messages } = openRouterTextRequest(await request.json());
      inputs.push(JSON.parse(messages[1]!.content));
      return openRouterTextResponse(
        JSON.stringify(inputs.length === 1 ? revised : recap),
      );
    }),
  );
  await accept(details.update({ params, headers, body: { files } }), [403]);
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const changed = await accept(
    details.update({ params, headers, body: { files } }),
    [200],
  );
  expect(changed.body.recap).toStrictEqual(revised);
  const renamed = await accept(
    details.update({
      params,
      headers,
      body: { files, instruction: "Review", displayName: "Inbox" },
    }),
    [200],
  );
  expect(renamed.body.recap).toStrictEqual(revised);
  const instruction = "Review the inbox";
  const edited = await accept(
    details.update({ params, headers, body: { instruction } }),
    [200],
  );
  expect(edited.body.recap).toStrictEqual(recap);
  expect(inputs).toMatchObject([
    {
      instruction: "Review",
      files,
      recapLanguageSample: [{ title: "Review requests" }],
    },
    {
      instruction,
      files,
      recapLanguageSample: [
        { title: "Review requests" },
        { title: "Ask for approval" },
      ],
    },
  ]);
  const copy = await accept(
    details.get({ headers, params: copyParams }),
    [200],
  );
  expect(copy.body.recap).toStrictEqual(recap);
  expect(copy.body.instruction).toBe("Review");

  server.use(
    http.post(OPENROUTER_URL, () => {
      return openRouterTextResponse("Invalid response");
    }),
  );
  await accept(details.update({ headers, params, body: { files: [] } }), [200]);
  const persisted = await accept(details.get({ headers, params }), [200]);
  expect(persisted.body.files).toStrictEqual([]);
  expect(persisted.body.recap).toBeNull();
});

test("workflow-recap-003 discards generation that races a private edit", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const created = await accept(
    collection.create({
      headers,
      body: { name: "review", instruction: "Start", recap },
    }),
    [201],
  );
  const params = { workflowId: created.body.id };
  const started = createDeferredPromise<void>(context.signal);
  const finish = createDeferredPromise<void>(context.signal);
  server.use(
    http.post(OPENROUTER_URL, async () => {
      started.resolve();
      await finish.promise;
      return openRouterTextResponse(JSON.stringify(revised));
    }),
  );
  const pending = details.update({
    params,
    headers,
    body: { instruction: "A slow edit" },
  });
  await started.promise;
  await accept(
    details.update({
      params,
      headers,
      body: { instruction: "A different workflow", recap },
    }),
    [200],
  );
  finish.resolve();
  await accept(pending, [409]);
  const result = await accept(details.get({ headers, params }), [200]);
  expect(result.body.instruction).toBe("A different workflow");
  expect(result.body.recap).toStrictEqual(recap);
});

test("workflow-recap-004 leaves legacy workflows untouched until a content edit", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const created = await accept(
    collection.create({
      headers,
      body: { name: "legacy", instruction: "Review" },
    }),
    [201],
  );
  const params = { workflowId: created.body.id };
  const inputs: unknown[] = [];
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const { messages } = openRouterTextRequest(await request.json());
      inputs.push(JSON.parse(messages[1]!.content));
      return openRouterTextResponse(JSON.stringify(revised));
    }),
  );
  const before = await accept(details.get({ params, headers }), [200]);
  expect(before.body.recap).toBeNull();
  const renamed = await accept(
    details.update({ headers, params, body: { name: "legacy-renamed" } }),
    [200],
  );
  expect(renamed.body.recap).toBeNull();
  const instruction = "Review requests and prepare drafts for approval.";
  await accept(
    details.update({ headers, params, body: { instruction } }),
    [200],
  );
  const saved = await accept(details.get({ params, headers }), [200]);
  expect(saved.body.recap).toStrictEqual(revised);
  expect(inputs).toMatchObject([{ instruction }]);
  expect(inputs[0]).not.toHaveProperty("recapLanguageSample");
});

test("workflow-recap-005 saves the edit and clears a stale recap when the OpenRouter deadline expires", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const created = await accept(
    collection.create({
      headers,
      body: { name: "deadline-flow", instruction: "Start", recap },
    }),
    [201],
  );
  const params = { workflowId: created.body.id };
  const deadline = new AbortController();
  const timeout = new DOMException("Workflow recap deadline", "TimeoutError");
  context.mocks.abortSignal.timeout.mockImplementation((milliseconds) => {
    if (milliseconds !== 8000) {
      return undefined;
    }
    context.mocks.abortSignal.timeout.mockReset();
    return deadline.signal;
  });
  let openRouterSignal: AbortSignal | undefined;
  server.use(
    http.post(OPENROUTER_URL, ({ request }) => {
      openRouterSignal = request.signal;
      deadline.abort(timeout);
      return openRouterTextResponse(JSON.stringify(revised));
    }),
  );

  const updated = await accept(
    details.update({
      headers,
      params,
      body: { instruction: "Updated after timeout" },
    }),
    [200],
  );
  expect(openRouterSignal?.reason).toBe(timeout);
  expect(updated.body.instruction).toBe("Updated after timeout");
  expect(updated.body.recap).toBeNull();
  const persisted = await accept(details.get({ headers, params }), [200]);
  expect(persisted.body.instruction).toBe("Updated after timeout");
  expect(persisted.body.recap).toBeNull();
});

test("workflow-recap-006 posts the recap only in the delegated chat that saves the workflow", async () => {
  const { actor, runnerGroup } = await fixture.entitledChatActor();
  const parent = await fixture.sendChatRun(actor, {
    prompt: "Delegate the review workflow setup",
  });
  const source = await fixture.api.executionInput(parent.runId);
  const child = await fixture.chat.createThread(actor, {});
  await fixture.requestSendEventWithBearer(
    okouTokenFromExecution(source),
    { threadId: child.id, prompt: "Save the review workflow" },
    [201],
  );
  const delegated =
    await createRunsApi(context).nextReceivedExecution(runnerGroup);
  const created = await accept(
    collection.create({
      headers: { authorization: "Bearer " + okouTokenFromExecution(delegated) },
      body: {
        name: "delegated-review",
        instruction: "Review incoming requests",
        chatThreadId: parent.threadId,
        recap,
        recapOperationId: randomUUID(),
      },
    }),
    [201],
  );

  await expect(listCards(actor, child.id)).resolves.toMatchObject([
    { runId: delegated.runId, workflowId: created.body.id, recap },
  ]);
  await expect(listCards(actor, parent.threadId)).resolves.toStrictEqual([]);
});

test("workflow-recap-007 creates one chat card from the saved definition when the agent omits the recap", async () => {
  const { actor } = await fixture.entitledChatActor();
  const run = await fixture.sendChatRun(actor, {
    prompt: "Save the review flow",
  });
  const execution = await fixture.api.executionInput(run.runId);
  const agent = {
    authorization: "Bearer " + okouTokenFromExecution(execution),
  };
  const body = {
    name: "review-requests",
    instruction: "Review incoming requests",
    files: [{ path: "approval.md", content: "Ask for approval" }],
  };
  const inputs: unknown[] = [];
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const { messages } = openRouterTextRequest(await request.json());
      inputs.push(JSON.parse(messages[1]!.content));
      return openRouterTextResponse(JSON.stringify(revised));
    }),
  );
  const created = await accept(
    collection.create({ headers: agent, body }),
    [201],
  );
  const params = { workflowId: created.body.id };
  const saved = await accept(details.get({ headers: agent, params }), [200]);
  expect(saved.body.recap).toStrictEqual(revised);
  await accept(collection.create({ headers: agent, body }), [409]);
  await expect(listCards(actor, run.threadId)).resolves.toMatchObject([
    { runId: run.runId, workflowId: params.workflowId, recap: revised },
  ]);
  expect(inputs).toMatchObject([body]);
});

test("workflow-recap-008 saves a chat workflow without a card when generation returns invalid data", async () => {
  const { actor } = await fixture.entitledChatActor();
  const run = await fixture.sendChatRun(actor, {
    prompt: "Save the review flow",
  });
  const execution = await fixture.api.executionInput(run.runId);
  const agent = {
    authorization: "Bearer " + okouTokenFromExecution(execution),
  };
  server.use(
    http.post(OPENROUTER_URL, () => {
      return openRouterTextResponse("Invalid response");
    }),
  );
  const body = { name: "review", instruction: "Review incoming requests" };
  const created = await accept(
    collection.create({ headers: agent, body }),
    [201],
  );
  const saved = await accept(
    details.get({ headers: agent, params: { workflowId: created.body.id } }),
    [200],
  );
  expect(saved.body).toMatchObject({ ...body, recap: null });
  await expect(listCards(actor, run.threadId)).resolves.toStrictEqual([]);
});
