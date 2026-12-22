import { HeadObjectCommand, PutObjectCommand } from "@aws-sdk/client-s3";
import { CHAT_RUN_TRANSIENT_ERROR_MESSAGE } from "@okouai/api-contracts/contracts/errors";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { apiTestS3PresignedUrl } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const actors = createBddApi(context);
const credentials = createRunExecutionCredentials(context, {
  preferences: false,
});

test(
  "pf-286 preserves the finalization failure in the persisted Run and its chat",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = actors.user();
    const run = await credentials.forActor(owner);

    const completed = await createWebhookCallbackApi(
      context,
    ).requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 1,
        failureReason: "finalization_failed",
        error: "Required output could not be persisted",
      },
      { authorization: `Bearer ${run.sandboxToken}` },
      [200],
    );
    await flushApiTasksForTest();

    expect(completed.body).toStrictEqual({ success: true, status: "failed" });
    createRouteMocks(context).clerk.session(
      owner.userId,
      owner.orgId,
      owner.orgRole,
    );
    const [outcome, events] = await Promise.all([
      createRunsApi(context).readThreadRunOutcome(
        owner,
        run.threadId,
        run.runId,
      ),
      readProjectedChatEvents(context, {
        threadId: run.threadId,
        headers: { authorization: "Bearer clerk-session" },
      }),
    ]);
    expect(outcome).toMatchObject({
      status: "failed",
      failureReason: "finalization_failed",
    });
    const errors = events.filter((event) => {
      return event.eventType === "run.failed" && event.runId === run.runId;
    });
    expect(errors).toMatchObject([
      {
        eventType: "run.failed",
        failureReason: "finalization_failed",
        content: CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
      },
    ]);
  },
);

function captureUploadTarget() {
  const targets: { bucket: string; key: string }[] = [];
  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client: unknown, request: unknown) => {
      if (
        request instanceof PutObjectCommand &&
        request.input.Bucket &&
        request.input.Key
      ) {
        targets.push({ bucket: request.input.Bucket, key: request.input.Key });
      }
      return Promise.resolve(apiTestS3PresignedUrl(request));
    },
  );
  return targets;
}

function saveUploadBytes(url: URL) {
  const object = { size: 0 };
  server.use(
    http.put(`${url.origin}${url.pathname}`, async ({ request }) => {
      object.size = (await request.arrayBuffer()).byteLength;
      return new HttpResponse(null, { status: 200 });
    }),
  );
  return object;
}

async function completeTogether<T>(
  target: { readonly bucket: string; readonly key: string },
  object: { readonly size: number },
  complete: () => Promise<T>,
) {
  const bothChecking = createDeferredPromise<void>(context.signal);
  const releaseChecks = createDeferredPromise<void>(context.signal);
  const storage = context.mocks.s3.send;
  const previous = storage.getMockImplementation();
  let checked = 0;
  storage.mockImplementation(async (request: unknown) => {
    if (
      !(request instanceof HeadObjectCommand) ||
      request.input.Bucket !== target.bucket ||
      request.input.Key !== target.key
    ) {
      return await previous?.(request);
    }
    checked += 1;
    if (checked === 2 && !bothChecking.settled()) {
      bothChecking.resolve();
    }
    await releaseChecks.promise;
    return { ContentLength: object.size, LastModified: nowDate() };
  });

  const first = complete();
  const second = complete();
  const arrived = await settleIncludingAbort(async () => {
    return await Promise.race([
      bothChecking.promise.then(() => {
        return true;
      }),
      first.then(() => {
        return false;
      }),
      second.then(() => {
        return false;
      }),
    ]);
  });
  if (!bothChecking.settled()) {
    bothChecking.resolve();
  }
  if (!releaseChecks.settled()) {
    releaseChecks.resolve();
  }
  const both = await Promise.allSettled([first, second]);
  if (!arrived.ok) {
    throw arrived.error;
  }
  expect(arrived.value).toBeTruthy();
  return both.map((result) => {
    if (result.status === "rejected") {
      throw result.reason;
    }
    return result.value;
  });
}

test(
  "pf-287 publishes one file and catalog identity when both first upload completions verify the object",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = actors.user();
    const run = await credentials.forActor(owner);
    const uploads = setupApp({
      context,
      routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
    })(uploadsContract);
    const auth = { authorization: `Bearer ${run.token}` };
    const contents = "Report from a Run";
    const size = Buffer.byteLength(contents);
    const filename = "report.txt";
    const targets = captureUploadTarget();

    const prepared = await accept(
      uploads.prepare({
        headers: auth,
        body: {
          filename,
          contentType: "text/plain",
          size,
          purpose: "artifact",
        },
      }),
      [200],
    );
    const [target] = targets;
    if (!target || !("uploadUrl" in prepared.body)) {
      throw new Error("Expected a single direct artifact upload target");
    }
    const object = saveUploadBytes(new URL(prepared.body.uploadUrl));
    const stored = await globalThis.fetch(prepared.body.uploadUrl, {
      method: "PUT",
      headers: prepared.body.uploadHeaders,
      body: contents,
    });
    expect(stored.status).toBe(200);
    expect(object.size).toBe(size);

    const receipts = await completeTogether(target, object, async () => {
      return await accept(
        uploads.complete({ headers: auth, body: { id: prepared.body.id } }),
        [200],
      );
    });
    const expectedFile = {
      id: prepared.body.id,
      filename,
      size,
      contentType: "text/plain",
      url: prepared.body.url,
    };
    expect(
      receipts.map((receipt) => {
        return receipt.body;
      }),
    ).toStrictEqual([expectedFile, expectedFile]);

    const chat = createChatFilesBddApi(context);
    const catalog = await chat.listArtifactCatalog(owner);
    const files = catalog.artifacts.filter((artifact) => {
      return (
        artifact.kind === "file" && artifact.sourceUrl === expectedFile.url
      );
    });
    expect(files).toHaveLength(1);
    const [artifact] = files;
    if (!artifact) {
      throw new Error("Expected the created file's catalog ID");
    }
    await expect(
      chat.getArtifactCatalogEntry(owner, artifact.id),
    ).resolves.toMatchObject({
      id: artifact.id,
      kind: "file",
      sourceChatThreadId: run.threadId,
      file: expectedFile,
    });
  },
);
