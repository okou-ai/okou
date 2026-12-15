import { http, HttpResponse } from "msw";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { server } from "../../../mocks/server";
import { sharedThreadRoutes } from "../shared-threads";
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
import { beforeEach, expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { env } from "../../../lib/env";
import { createDeferredPromise } from "../../utils";
import { workflowsRoutes } from "../workflows";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { mockR2BundleSigning } from "./helpers/execution-content-bundle";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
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
  mockR2BundleSigning();
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const bucket = `https://${env("R2_USER_STORAGES_BUCKET_NAME")}.${env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com`;
  const bundles = `${bucket}/bundles/v1/*`;
  const archives = `${bucket}/workflow-attachments/*`;
  const objects = new Map<string, ArrayBuffer>();
  // The step.md archive is uploaded as a single part and read after completion.
  const uploads = new Map<string, { path: string; part?: ArrayBuffer }>();
  server.use(
    http.head(bundles, ({ request }) => {
      const body = objects.get(new URL(request.url).pathname);
      return body
        ? new HttpResponse(null, {
            headers: { "Content-Length": String(body.byteLength) },
          })
        : new HttpResponse(null, { status: 404 });
    }),
    http.put(bundles, async ({ request }) => {
      const { pathname } = new URL(request.url);
      if (
        request.headers.get("If-None-Match") === "*" &&
        objects.has(pathname)
      ) {
        return new HttpResponse(null, { status: 412 });
      }
      objects.set(pathname, await request.arrayBuffer());
      return new HttpResponse(null);
    }),
    http.post(archives, ({ request }) => {
      const { pathname, searchParams } = new URL(request.url);
      if (searchParams.has("uploads")) {
        const uploadId = randomUUID();
        uploads.set(uploadId, { path: pathname });
        return HttpResponse.xml(
          `<InitiateMultipartUploadResult><UploadId>${uploadId}</UploadId></InitiateMultipartUploadResult>`,
        );
      }
      const uploadId = searchParams.get("uploadId") ?? "";
      const upload = uploads.get(uploadId);
      if (!upload?.part || upload.path !== pathname) {
        return new HttpResponse(null, { status: 404 });
      }
      uploads.delete(uploadId);
      objects.set(pathname, upload.part);
      return HttpResponse.xml("<CompleteMultipartUploadResult/>");
    }),
    http.put(archives, async ({ request }) => {
      const { pathname, searchParams } = new URL(request.url);
      const upload = uploads.get(searchParams.get("uploadId") ?? "");
      if (upload?.path !== pathname || searchParams.get("partNumber") !== "1") {
        return new HttpResponse(null, { status: 400 });
      }
      upload.part = await request.arrayBuffer();
      return new HttpResponse(null, { headers: { ETag: '"part-1"' } });
    }),
    http.get(`${bucket}/*`, ({ request }) => {
      const body = objects.get(new URL(request.url).pathname);
      return body
        ? new HttpResponse(body, {
            headers: { "Content-Length": String(body.byteLength) },
          })
        : HttpResponse.xml("<Error><Code>NoSuchKey</Code></Error>", {
            status: 404,
          });
    }),
  );
});

test("workflow-recap-001 saves both views in a single message regardless of the creator's switch", async () => {
  const { actor } = await fixture.entitledChatActor();
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: requireOrgId(actor) },
    { [FeatureSwitchKey.WorkflowRecap]: false },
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
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: requireOrgId(actor) },
    { [FeatureSwitchKey.WorkflowRecap]: true },
  );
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
  const manual = {
    steps: [{ title: "Changed privately" }],
    outputs: [],
    mermaid: "flowchart TD\n  A[Changed privately]",
  };
  mockGoogleText();
  server.use(
    http.post(VERTEX_TEXT_URL, () => {
      return vertexTextResponse(JSON.stringify(manual));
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

test("workflow-recap-002 refreshes from saved files and instructions only for authorized content changes", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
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
  const viewer = { userId: "user_" + randomUUID(), orgId: owner.orgId };
  await updateFeatureSwitchesForUser(context, viewer, {
    [FeatureSwitchKey.WorkflowRecap]: true,
  });
  const files = [{ path: "step.md", content: "Ask for approval" }];
  mockGoogleText();
  const inputs: unknown[] = [];
  server.use(
    http.post(VERTEX_TEXT_URL, async ({ request }) => {
      const { contents } = vertexTextRequest(await request.json(), request.url);
      inputs.push(JSON.parse(contents[0]!.parts[0]!.text));
      return vertexTextResponse(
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
    http.post(VERTEX_TEXT_URL, () => {
      return vertexTextResponse("Invalid response");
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

test("workflow-recap-004 leaves legacy workflows untouched until a content edit, and respects the switch", async () => {
  const owner = {
    userId: "user_" + randomUUID(),
    orgId: "org_" + randomUUID(),
  };
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WorkflowRecap]: true,
  });
  const created = await accept(
    collection.create({
      headers,
      body: { name: "legacy", instruction: "Review" },
    }),
    [201],
  );
  const params = { workflowId: created.body.id };
  mockGoogleText();
  const inputs: unknown[] = [];
  server.use(
    http.post(VERTEX_TEXT_URL, async ({ request }) => {
      const { contents } = vertexTextRequest(await request.json(), request.url);
      inputs.push(JSON.parse(contents[0]!.parts[0]!.text));
      return vertexTextResponse(JSON.stringify(revised));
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
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WorkflowRecap]: false,
  });
  const changed = await accept(
    details.update({
      headers,
      params,
      body: { instruction: "A different task" },
    }),
    [200],
  );
  expect(changed.body.recap).toBeNull();
  expect(inputs).toMatchObject([{ instruction }]);
  expect(inputs[0]).not.toHaveProperty("recapLanguageSample");
});
