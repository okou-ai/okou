import { randomUUID } from "node:crypto";
import { cronCleanupBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { runnersSteerContract } from "@okouai/api-contracts/contracts/runners";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import {
  GMAIL_RUN_FILE_PREFIX,
  gmailAttachmentInputId,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createBddApi } from "./helpers/api-bdd";
import { cronCleanupBackgroundJobsRoutes } from "../cron-cleanup-background-jobs";
import { gmailRunAttachmentRoutes } from "../gmail-run-attachments";
import { runnersRoutes } from "../runners";
import { webFileUrlRoutes } from "../web-file-url";
import {
  createChatEventsFixture,
  eventBackedContents,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";

const context = testContext();
const fixture = createChatEventsFixture(context);
const app = setupApp({
  context,
  routes: [
    ...gmailRunAttachmentRoutes,
    ...webFileUrlRoutes,
    ...runnersRoutes,
    ...cronCleanupBackgroundJobsRoutes,
  ],
});
const files = app(webFilesContract);
const steer = app(runnersSteerContract);
const cron = app(cronCleanupBackgroundJobsContract);

function upload(decision?: string) {
  const form = new FormData();
  if (decision) {
    form.append("decision", decision);
  }
  form.append(
    "file",
    new File(["invoice"], "invoice.pdf", { type: "application/pdf" }),
  );
  form.append("file", new File(["items"], "items.csv", { type: "text/csv" }));
  return form;
}

async function requestFiles(
  options: { enabled?: boolean; external?: boolean } = {},
) {
  const { actor } = await fixture.entitledNativeChatActor();
  await fixture.connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: options.enabled ?? true,
  });
  const { threadId, runId } = await fixture.sendChatRun(actor, {
    prompt: "Read my invoice",
    model: "claude-fable-5-1",
  });
  const original = await fixture.runExecution(runId);
  await fixture.webhooks.requestAgentEvents(
    {
      runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: {
            content: [
              {
                type: "text",
                text: `Save invoice.pdf in Gmail.\n\n[Choose file](${options.external ? "https://example.org" : ""}/chats/${threadId}#gmail-attachment)`,
              },
            ],
          },
        },
      ],
    },
    original.sandboxHeaders,
    [200],
  );
  const page = await fixture.chat.listThreadEvents(actor, threadId);
  const reply = eventBackedContents(page.events, runId)[0]!;
  const params = { threadId, sourceEventId: reply.id };
  const headers = fixture.sessionHeaders(actor);
  const storage = fixture.mockPiObjectStore();
  return { actor, storage, params, headers, threadId, runId, original, reply };
}

async function cleanup() {
  await accept(
    cron.cleanup({
      headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
    }),
    [200],
  );
}

test("an inactive handoff or a different user cannot stage a file", async () => {
  const { actor, storage, params, headers, runId, original } =
    await requestFiles({ enabled: false });
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params,
      body: upload("allow_once"),
    }),
    [404],
  );
  await fixture.connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const other = createBddApi(context).user();
  await fixture.connectors.updateFeatureSwitches(other, {
    _googleOAuthRemediation: true,
  });
  await accept(
    files.continueWithGmailAttachments({
      headers: fixture.sessionHeaders(other),
      params,
      body: upload("allow_once"),
    }),
    [404],
  );
  expect(storage.size).toBe(0);
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
});

test("a lookalike link on another site grants no upload", async () => {
  const { storage, params, headers, runId, original } = await requestFiles({
    external: true,
  });
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params,
      body: upload("allow_once"),
    }),
    [404],
  );
  expect(storage.size).toBe(0);
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
});

test("one approved card queues an isolated file input, even when the original run is live", async () => {
  const { actor, storage, params, headers, threadId, runId, original, reply } =
    await requestFiles();
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params: { ...params, sourceEventId: randomUUID() },
      body: upload("allow_once"),
    }),
    [404],
  );
  await accept(
    files.continueWithGmailAttachments({ headers, params, body: upload() }),
    [400],
  );
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params,
      body: upload("always"),
    }),
    [400],
  );
  const invalid = upload("allow_once");
  invalid.append("file", new File([], "empty.pdf"));
  await accept(
    files.continueWithGmailAttachments({ headers, params, body: invalid }),
    [400],
  );
  const oversized = upload("allow_once");
  for (let i = 0; i < 9; i++) {
    oversized.append("file", new File(["x"], "extra.pdf"));
  }
  await accept(
    files.continueWithGmailAttachments({ headers, params, body: oversized }),
    [400],
  );
  expect(storage.size).toBe(0);
  const approved = () => {
    return files.continueWithGmailAttachments({
      headers,
      params,
      body: upload("allow_once"),
    });
  };
  await accept(approved(), [201]);
  await accept(approved(), [201]);
  await flushWaitUntilForTest();
  const inputId = gmailAttachmentInputId(threadId, reply.id);
  const queued = await fixture.chat.listThreadEvents(actor, threadId);
  const pending = queued.events.find((event) => {
    return event.id === inputId;
  });
  if (pending?.eventType !== "input.prompt") {
    throw new Error("Expected the approved input to be queued");
  }
  const parts = pending.userMessage.parts.filter((part) => {
    return part.type === "file";
  });
  expect(
    parts.map((part) => {
      return part.filenameSnapshot;
    }),
  ).toStrictEqual(["invoice.pdf", "items.csv"]);
  const fileId = parts[0]!.fileId;
  const key = `${env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")}/private-artifacts/gmail-inputs/${fileId.slice(GMAIL_RUN_FILE_PREFIX.length)}`;
  expect(storage.get(key)?.toString()).toBe("invoice");
  expect(
    [...storage.keys()].filter((path) => {
      return path.includes("/gmail-inputs/");
    }),
  ).toHaveLength(2);
  const query = { file_id: fileId };
  await accept(files.fileUrl({ headers, query }), [404]);
  const firstToken = okouTokenFromExecution(original.execution);
  await accept(
    files.fileUrl({
      headers: { authorization: `Bearer ${firstToken}` },
      query,
    }),
    [404],
  );
  const poll = await accept(
    steer.next({ headers: original.sandboxHeaders, params: { runId } }),
    [200],
  );
  expect(poll.body.input).toBeNull();
  await accept(
    steer.steered({
      headers: original.sandboxHeaders,
      params: { runId, eventId: inputId },
      body: {},
    }),
    [404],
  );
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
  const resumed = await fixture.waitForThreadMessages(
    actor,
    threadId,
    (events) => {
      return events.some((event) => {
        return event.revokesEventId === inputId;
      });
    },
  );
  const followups = resumed.events.filter((event) => {
    return event.revokesEventId === inputId;
  });
  expect(followups).toHaveLength(1);
  const nextId = followups[0]!.runId!;
  expect(nextId).not.toBe(runId);
  const next = await fixture.runExecution(nextId);
  expect(next.execution.prompt).toContain(
    `[Web file] invoice.pdf (application/pdf)\n   [ID] ${fileId}`,
  );
  expect(next.execution.prompt).toContain(reply.id);
  const token = okouTokenFromExecution(next.execution);
  const read = () => {
    return files.fileUrl({
      headers: { authorization: `Bearer ${token}` },
      query,
    });
  };
  const download = await accept(read(), [200]);
  expect(download.body.publicUrl).toBeNull();
  expect(Date.parse(download.body.expiresAt) - now()).toBeLessThanOrEqual(
    60_000,
  );
  mockNow(now() + 10 * 60 * 1000);
  await cleanup();
  expect(storage.has(key)).toBeTruthy();
  await fixture.completeChatRunOk(nextId, next.sandboxHeaders);
  await flushWaitUntilForTest();
  await accept(read(), [401, 403, 404]);
  await cleanup();
  expect(storage.has(key)).toBeFalsy();
});
