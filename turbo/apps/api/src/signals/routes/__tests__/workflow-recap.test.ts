import { http } from "msw";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { server } from "../../../mocks/server";
import { sharedThreadRoutes } from "../shared-threads";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
import {
  mockGoogleText,
  VERTEX_TEXT_URL,
  vertexTextRequest,
  vertexTextResponse,
} from "./helpers/google-text";
import { randomUUID } from "node:crypto";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { readWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { createDeferredPromise } from "../../utils";
import { workflowsRoutes } from "../workflows";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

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
});
const revised = Object.freeze({
  ...recap,
  steps: [...recap.steps, { title: "Ask for approval" }],
});

test("workflow-recap-001 saves each card in its originating chat without rewriting earlier events", async () => {
  const { actor } = await fixture.entitledChatActor();
  installWorkflowVolumeS3Fixture(context);
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: requireOrgId(actor) },
    { [FeatureSwitchKey.WorkflowRecap]: true },
  );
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
  const cards = async (threadId: string) => {
    const history = await fixture.chat.listThreadEvents(actor, threadId);
    return history.events.flatMap((event) => {
      const card =
        event.eventType === "output.message" && event.content
          ? readWorkflowRecap(event.content)
          : null;
      return card ? [card] : [];
    });
  };
  await expect(cards(first.threadId)).resolves.toStrictEqual([
    {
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
  installSharedThreadStorage(context);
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
  await expect(cards(second.threadId)).resolves.toMatchObject([
    { name: body.name, recap: revised },
  ]);
  const changed = await accept(
    details.update({
      params,
      headers,
      body: { instruction: "Changed privately" },
    }),
    [200],
  );
  expect(changed.body.recap).toBeNull();
  await expect(cards(first.threadId)).resolves.toMatchObject([{ recap }]);
  await expect(cards(second.threadId)).resolves.toMatchObject([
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

test("workflow-recap-002 checks the editor and saved revision before regenerating", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  installWorkflowVolumeS3Fixture(context);
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WorkflowRecap]: true,
  });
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
  const stale = { expectedUpdatedAt: new Date(0).toISOString() };
  await accept(
    details.regenerateRecap({ params, headers, body: stale }),
    [409],
  );
  const viewer = { userId: "user_" + randomUUID(), orgId: owner.orgId };
  await updateFeatureSwitchesForUser(context, viewer, {
    [FeatureSwitchKey.WorkflowRecap]: true,
  });
  await accept(
    details.regenerateRecap({
      params,
      headers,
      body: { expectedUpdatedAt: saved.body.updatedAt },
    }),
    [403],
  );
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const original = await accept(details.get({ params, headers }), [200]);
  expect(original.body.recap).toStrictEqual(recap);
  mockGoogleText();
  server.use(
    http.post(VERTEX_TEXT_URL, () => {
      return vertexTextResponse(JSON.stringify(revised));
    }),
  );
  const body = { expectedUpdatedAt: saved.body.updatedAt };
  await accept(details.regenerateRecap({ params, headers, body }), [200]);
  const regenerated = await accept(details.get({ params, headers }), [200]);
  expect(regenerated.body).toStrictEqual({ ...original.body, recap: revised });
  server.use(
    http.post(VERTEX_TEXT_URL, () => {
      return vertexTextResponse("Invalid response");
    }),
  );
  await accept(details.regenerateRecap({ params, headers, body }), [503]);
  const unchanged = await accept(details.get({ params, headers }), [200]);
  expect(unchanged.body.recap).toStrictEqual(revised);
  const copy = await accept(
    details.get({ headers, params: copyParams }),
    [200],
  );
  expect(copy.body.recap).toStrictEqual(recap);
  const replaced = await accept(
    details.update({
      headers,
      params: copyParams,
      body: {
        files: [{ path: "step.md", content: "Replace the approval step" }],
      },
    }),
    [200],
  );
  expect(replaced.body.recap).toBeNull();
});

test("workflow-recap-003 discards generation that races a private edit", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  installWorkflowVolumeS3Fixture(context);
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WorkflowRecap]: true,
  });
  const created = await accept(
    collection.create({
      headers,
      body: { name: "review", instruction: "Start", recap },
    }),
    [201],
  );
  const params = { workflowId: created.body.id };
  const original = await accept(details.get({ headers, params }), [200]);
  const started = createDeferredPromise<void>(context.signal);
  const finish = createDeferredPromise<void>(context.signal);
  mockGoogleText();
  server.use(
    http.post(VERTEX_TEXT_URL, async () => {
      started.resolve();
      await finish.promise;
      return vertexTextResponse(JSON.stringify(revised));
    }),
  );
  const pending = details.regenerateRecap({
    params,
    headers,
    body: { expectedUpdatedAt: original.body.updatedAt },
  });
  await started.promise;
  await accept(
    details.update({
      params,
      headers,
      body: { instruction: "A different workflow" },
    }),
    [200],
  );
  finish.resolve();
  await accept(pending, [409]);
  const result = await accept(details.get({ headers, params }), [200]);
  expect(result.body.instruction).toBe("A different workflow");
  expect(result.body.recap).toBeNull();
});

test("workflow-recap-004 supplies the saved language sample separately from the current instructions", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  installWorkflowVolumeS3Fixture(context);
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WorkflowRecap]: true,
  });
  const instruction = "Review requests and prepare drafts for approval.";
  const chinese = {
    steps: [{ title: "整理请求", description: "起草回复并等待审核" }],
    outputs: ["草稿"],
  };
  mockGoogleText();
  const inputs: unknown[] = [];
  server.use(
    http.post(VERTEX_TEXT_URL, async ({ request }) => {
      const { contents } = vertexTextRequest(await request.json(), request.url);
      inputs.push(JSON.parse(contents[0]!.parts[0]!.text));
      return vertexTextResponse(JSON.stringify(revised));
    }),
  );
  for (const [name, prior] of [
    ["with-recap", chinese],
    ["without-recap", undefined],
  ] as const) {
    const created = await accept(
      collection.create({ headers, body: { name, instruction, recap: prior } }),
      [201],
    );
    const params = { workflowId: created.body.id };
    const saved = await accept(details.get({ params, headers }), [200]);
    await accept(
      details.regenerateRecap({
        params,
        headers,
        body: { expectedUpdatedAt: saved.body.updatedAt },
      }),
      [200],
    );
  }
  expect(inputs[0]).toMatchObject({
    instruction,
    recapLanguageSample: chinese.steps,
  });
  expect(inputs[1]).toMatchObject({ instruction });
  expect(inputs[1]).not.toHaveProperty("recapLanguageSample");
});
