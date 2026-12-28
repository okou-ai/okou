import { chatEventNormalSendBodySchema } from "@okouai/api-contracts/contracts/chat-event-send";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  attachment,
  conversation,
  fileParts,
  serveUploaded,
  uploadedArtifact,
  userRow,
} from "./attachment-preview-boundaries.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  createChatRunFixtures,
  findButton,
  NEW_CHAT_PATH,
  promptEvent,
  publishRunUpdate,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function uploader(host?: string) {
  await setupPage({ context, path: RUN_PATH, host });
  await findComposerEditor();
  const picker = document.querySelector<HTMLInputElement>(
    "input[type=file][multiple]",
  );
  if (!picker) {
    throw new Error("File picker unavailable");
  }
  return picker;
}

const origin = "https://storage.example.test";
const metadata = (
  file: { filename: string; contentType: string; size: number },
  id: string,
) => {
  return {
    id,
    ...file,
    url: "http://localhost/api/web/file-url?file_id=" + id,
  };
};

test("chat-continuity-uploads-001 each file uses its own MIME type and storage receives no credentials", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const types = new Map<string, string>(),
    requests = new Map<string, Request>();
  context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
    types.set(body.filename, body.contentType);
    return respond(200, {
      ...metadata(body, body.filename),
      uploadUrl: origin + "/" + body.filename,
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(origin + "/:name", ({ request }) => {
    requests.set(new URL(request.url).pathname.slice(1), request);
    return new HttpResponse(null, { status: 200 });
  });
  context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
    return respond(
      200,
      metadata(
        { filename: body.id, contentType: types.get(body.id)!, size: 4 },
        body.id,
      ),
    );
  });
  const picker = await uploader();
  await userEvent.upload(picker, [
    new File(["note"], "plan.md"),
    new File(["data"], "plot.xx76"),
  ]);
  for (const [name, mime] of [
    ["plan.md", "text/markdown"],
    ["plot.xx76", "application/octet-stream"],
  ]) {
    await findFastControl("button", "Remove " + name);
    expect(types.get(name)).toBe(mime);
    const request = requests.get(name)!;
    expect(request.credentials).not.toBe("include");
    for (const header of [
      "cookie",
      "authorization",
      "x-client-type",
      "x-vercel-protection-bypass",
    ]) {
      expect(request.headers.has(header)).toBeFalsy();
    }
  }
});

function captureSentParts() {
  const sent = context.mocks.deferred<UserMessageDocument["parts"]>();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    onSendRequest: ({ userMessage }) => {
      return sent.resolve(userMessage?.parts ?? []);
    },
  });
  return sent.promise;
}

function sentFileIds(parts: UserMessageDocument["parts"]) {
  return parts.flatMap((part) => {
    return part.type === "file" ? [part.fileId] : [];
  });
}

test("chat-continuity-uploads-015 a new signed URL recovers a single-part upload without reselecting it", async () => {
  const sent = captureSentParts();
  const plans: string[] = [];
  const transfers: string[] = [];
  const confirmed: string[] = [];
  const file = new File(["full contents"], "notes.txt", { type: "text/plain" });
  context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
    const id = crypto.randomUUID();
    plans.push(id);
    return respond(200, {
      ...metadata(body, id),
      url: "/artifacts/" + id.replaceAll("-", "") + ".txt",
      uploadUrl: origin + "/" + id,
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(origin + "/:id", async ({ request, params }) => {
    transfers.push(await request.text());
    return params.id === plans[0]
      ? HttpResponse.error()
      : new HttpResponse(null, { status: 200 });
  });
  context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
    confirmed.push(body.id);
    return respond(
      200,
      metadata(
        { filename: file.name, contentType: file.type, size: file.size },
        body.id,
      ),
    );
  });
  await userEvent.upload(await uploader(), file);
  await findFastControl("button", "Remove notes.txt");
  await waitFor(() => {
    expect(queryFastControl("button", "Send")).toBeEnabled();
  });
  click(await findFastControl("button", "Send"));
  expect(sentFileIds(await sent)).toStrictEqual([plans[1]]);
  expect(transfers).toHaveLength(5);
  expect(new Set(transfers)).toStrictEqual(new Set(["full contents"]));
  expect(confirmed).toStrictEqual([plans[1]]);
  expect(screen.queryByText(/failed to upload/i)).toBeNull();
});

test("chat-continuity-uploads-016 an unreadable failed file can be removed without losing the draft", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const file = new File(["original"], "gone.txt", { type: "text/plain" });
  context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
    return respond(200, {
      ...metadata(body, crypto.randomUUID()),
      uploadUrl: origin + "/gone",
      uploadHeaders: {},
    });
  });
  let attempts = 0;
  context.mocks.http.put(origin + "/gone", () => {
    if (++attempts === 4) {
      vi.spyOn(file, "slice").mockImplementation(() => {
        throw new DOMException("Local content unavailable", "NotReadableError");
      });
    }
    return HttpResponse.error();
  });
  const input = await uploader();
  await fill(await findComposerEditor(), "Keep the text");
  await userEvent.upload(input, file);
  await screen.findByText(
    "gone.txt is no longer available. Upload it again to send.",
  );
  expect(attempts).toBe(4);
  expect(queryFastControl("button", /Retry.*gone\.txt/u)).toBeNull();
  click(await findFastControl("button", "Remove gone.txt"));
  await waitFor(() => {
    expect(queryFastControl("button", "Send")).toBeEnabled();
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Keep the text",
  );
});

test.each(["keyboard", "pointer"])(
  "chat-continuity-uploads-004 a %s retry keeps the ready file and caption",
  async (activation) => {
    const sent = captureSentParts();
    const records = new Map<string, ReturnType<typeof metadata>>();
    let readyId: string | undefined;
    const failedPuts: string[] = [];
    context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
      const file = metadata(body, crypto.randomUUID());
      records.set(file.id, file);
      if (body.filename === "ready.txt") {
        readyId ??= file.id;
      }
      return respond(200, {
        ...file,
        uploadUrl: origin + "/" + body.filename + "/" + file.id,
        uploadHeaders: {},
      });
    });
    context.mocks.http.put(origin + "/ready.txt/*", () => {
      return new HttpResponse(null, { status: 200 });
    });
    let offline = true;
    context.mocks.http.put(origin + "/failed.txt/*", ({ request }) => {
      failedPuts.push(request.url);
      return offline
        ? HttpResponse.error()
        : new HttpResponse(null, { status: 200 });
    });
    context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
      return respond(200, records.get(body.id)!);
    });
    const picker = await uploader();
    await fill(await findComposerEditor(), "Ship both files");
    await userEvent.upload(
      picker,
      ["ready", "failed"].map((n) => {
        return new File([n], n + ".txt", { type: "text/plain" });
      }),
    );
    await screen.findByText("Failed to upload failed.txt.");
    expect(screen.getAllByText("Failed to upload failed.txt.")).toHaveLength(1);
    await findFastControl("button", "Remove ready.txt");
    expect(failedPuts).toHaveLength(5);
    expect(new Set(failedPuts.slice(0, 4)).size).toBe(1);
    expect(failedPuts[4]).not.toBe(failedPuts[0]);
    const retry = await findFastControl("button", /^Retry\s*failed\.txt$/u);
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    offline = false;
    if (activation === "keyboard") {
      retry.focus();
      await userEvent.keyboard("{Enter}");
    } else {
      click(retry);
    }
    await waitFor(() => {
      expect(queryFastControl("button", "Send")).toBeEnabled();
    });
    click(await findFastControl("button", "Send"));
    const parts = await sent;
    const replacementId = new URL(failedPuts.at(-1)!).pathname
      .split("/")
      .at(-1);
    expect(new Set(failedPuts).size).toBe(3);
    expect(sentFileIds(parts)).toStrictEqual([readyId, replacementId]);
    expect(parts).toContainEqual(
      expect.objectContaining({ type: "text", text: "Ship both files" }),
    );
  },
);

test("chat-continuity-uploads-013 a file exactly at the limit starts uploading and can be cancelled", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const prepared = context.mocks.deferred<number>();
  const held = context.mocks.deferred<void>();
  context.mocks.api(uploadsContract.prepare, async ({ body, respond }) => {
    prepared.resolve(body.size);
    await held.promise;
    return respond(500, {
      error: { code: "INTERNAL_ERROR", message: "Unused" },
    });
  });
  const recording = new File(["a"], "recording.webm", { type: "video/webm" });
  Object.defineProperty(recording, "size", { value: 5 * 1024 ** 3 });
  await userEvent.upload(await uploader(), recording);
  const cancel = await findFastControl(
    "button",
    "Cancel upload recording.webm",
  );
  await expect(screen.findByRole("progressbar")).resolves.toBeInTheDocument();
  await expect(prepared.promise).resolves.toBe(5 * 1024 ** 3);
  click(cancel);
  await waitFor(() => {
    return expect(cancel).not.toBeInTheDocument();
  });
  held.resolve();
});

async function multipartRecording(missing = false) {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const block = 5 * 1024 * 1024,
    id = crypto.randomUUID(),
    filename = "review.webm",
    size = 4 * block + 1;
  const meta = metadata({ filename, contentType: "video/webm", size }, id);
  const transfers = Array.from({ length: 5 }, () => {
    return {
      started: context.mocks.deferred<number>(),
      release: context.mocks.deferred<void>(),
      cancelled: context.mocks.deferred<void>(),
    };
  });
  const finalizing = context.mocks.deferred<void>(),
    completed = context.mocks.deferred<void>();
  context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
    expect(body.multipart).toBeTruthy();
    return respond(200, {
      ...meta,
      multipart: {
        uploadId: "review-session",
        partSize: block,
        parts: transfers.map((_, i) => {
          return {
            partNumber: i + 1,
            uploadUrl: origin + "/part/" + String(i + 1),
          };
        }),
      },
    });
  });
  context.mocks.api(uploadsContract.completeMultipart, async ({ respond }) => {
    finalizing.resolve();
    await completed.promise;
    if (missing) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Multipart upload not found" },
      });
    }
    return respond(200, { id, url: meta.url });
  });
  const partRequests = new Map<string, EventTarget>();
  class StoragePart extends EventTarget {
    readonly upload = new EventTarget();
    status = 0;
    private url = "";
    private cancelled = false;
    open(method: string, url: string) {
      if (method !== "PUT" || !url.startsWith(origin + "/part/")) {
        throw new Error("Unexpected storage destination " + url);
      }
      this.url = url;
      partRequests.set(url, this.upload);
    }
    readonly headers = new Headers();
    setRequestHeader(name: string, value: string) {
      this.headers.set(name, value);
    }
    async send(body: Blob) {
      const transfer =
        transfers[Number(new URL(this.url).pathname.split("/").at(-1)) - 1]!;
      transfer.started.resolve(body.size);
      await transfer.release.promise;
      if (!this.cancelled) {
        this.status = 200;
        this.dispatchEvent(new Event("load"));
      }
    }
    abort() {
      this.cancelled = true;
      transfers[
        Number(new URL(this.url).pathname.split("/").at(-1)) - 1
      ]!.cancelled.resolve();
      this.dispatchEvent(new Event("abort"));
    }
  }
  vi.stubGlobal("XMLHttpRequest", StoragePart);
  // Storage observes byte ranges and progress, never the recording contents.
  const recording = new File([], filename, { type: "video/webm" });
  Object.defineProperty(recording, "size", { value: size });
  vi.spyOn(recording, "slice").mockImplementation(
    (start = 0, end = size, type = "") => {
      const part = new Blob([], { type });
      Object.defineProperty(part, "size", {
        value: Math.min(end, size) - start,
      });
      return part;
    },
  );
  await userEvent.upload(await uploader(), recording);
  return { transfers, partRequests, finalizing, completed, block };
}

test("chat-continuity-uploads-006 progress tracks uploaded bytes and waits at 99 until finalization", async () => {
  const { transfers, partRequests, block, completed, finalizing } =
    await multipartRecording();
  await Promise.all(
    transfers.slice(0, 4).map((t) => {
      return t.started.promise;
    }),
  );
  expect(transfers[4]!.started.settled()).toBeFalsy();
  const bar = await screen.findByRole("progressbar");
  partRequests.get(origin + "/part/1")!.dispatchEvent(
    new ProgressEvent("progress", {
      loaded: block / 2,
      total: block,
      lengthComputable: true,
    }),
  );
  await waitFor(() => {
    return expect(bar).toHaveAttribute("aria-valuenow", "12");
  });
  transfers[1]!.release.resolve();
  await expect(transfers[4]!.started.promise).resolves.toBe(1);
  await waitFor(() => {
    return expect(bar).toHaveAttribute("aria-valuenow", "37");
  });
  for (const t of transfers) {
    if (!t.release.settled()) {
      t.release.resolve();
    }
  }
  await finalizing.promise;
  expect(bar).toHaveAttribute("aria-valuenow", "99");
  completed.resolve();
  await findFastControl("button", "Remove review.webm");
  expect(bar).not.toBeInTheDocument();
});

test("chat-continuity-uploads-014 cancelling four active parts leaves the fifth part queued", async () => {
  const { transfers } = await multipartRecording();
  await Promise.all(
    transfers.slice(0, 4).map((t) => {
      return t.started.promise;
    }),
  );
  expect(transfers[4]!.started.settled()).toBeFalsy();
  const progress = await screen.findByRole("progressbar");
  click(await findFastControl("button", "Cancel upload review.webm"));
  await waitFor(() => {
    return expect(progress).not.toBeInTheDocument();
  });
  await Promise.all(
    transfers.slice(0, 4).map((t) => {
      return t.cancelled.promise;
    }),
  );
  expect(transfers[4]!.started.settled()).toBeFalsy();
  expect(screen.queryByText(/failed to upload/i)).toBeNull();
  for (const t of transfers) {
    if (!t.release.settled()) {
      t.release.resolve();
    }
  }
});

test("A completed private upload remains removable in the chat composer", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const id = crypto.randomUUID();
  const file = {
    ...metadata(
      { filename: "private.txt", contentType: "text/plain", size: 6 },
      id,
    ),
    url: "https://app.okou.ai/artifacts/" + id.replaceAll("-", "") + ".txt",
  };
  const finalized = context.mocks.deferred<string>();
  const complete = context.mocks.deferred<void>();
  context.mocks.api(uploadsContract.prepare, ({ respond }) => {
    return respond(200, {
      ...file,
      uploadUrl: origin + "/private",
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(origin + "/private", () => {
    return new HttpResponse(null, { status: 200 });
  });
  context.mocks.api(uploadsContract.complete, async ({ body, respond }) => {
    if (!finalized.settled()) {
      finalized.resolve(body.id);
    }
    await complete.promise;
    return respond(200, file);
  });
  await userEvent.upload(
    await uploader("app.okou.ai"),
    new File(["secret"], file.filename, { type: "text/plain" }),
  );
  await expect(finalized.promise).resolves.toBe(id);
  await fill(await findComposerEditor(), "Summarize the private note");
  complete.resolve();
  const remove = await findFastControl("button", "Remove private.txt");
  click(remove);
  await waitFor(() => {
    expect(remove).not.toBeInTheDocument();
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Summarize the private note",
  );
});

test("chat-continuity-uploads-011 The recording shows the storage finalization error after its parts have transferred", async () => {
  const upload = await multipartRecording(true);
  for (const transfer of upload.transfers) {
    transfer.release.resolve();
  }
  await upload.finalizing.promise;
  const message = await findComposerEditor();
  await fill(message, "Keep this recording draft");
  upload.completed.resolve();
  await screen.findByText("Multipart upload not found");
  expect(screen.getAllByText("Multipart upload not found")).toHaveLength(1);
  expect(screen.queryByText(/failed to upload/i)).toBeNull();
  expect(message).toHaveTextContent("Keep this recording draft");
});

const { installRunChat } = createChatRunFixtures(context);
const retryLabel = "Retry sending message";
const prompt = "Review the quarterly report";

test("Retrying a disconnected send keeps the original request and only one bubble through confirmation", async () => {
  const events: MockChatEventInput[] = [];
  installRunChat({ chatEvents: events });
  const requests: unknown[] = [];
  const gate = context.mocks.deferred<void>();
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    const body = chatEventNormalSendBodySchema.parse(await request.json());
    requests.push(body);
    if (requests.length === 1) {
      return HttpResponse.error();
    }
    await gate.promise;
    return HttpResponse.json(
      { threadId: body.threadId, createdAt: "2026-08-01T10:00:01Z" },
      { status: 201 },
    );
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText(prompt);
  const retry = await findButton(retryLabel);
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
  const editor = screen.getByRole("textbox", { name: "Message" });
  await fill(editor, "Keep this separate draft");
  click(retry);
  await screen.findByText("Thinking...");
  expect(editor).toHaveTextContent("Keep this separate draft");
  await waitFor(() => {
    return expect(requests).toHaveLength(2);
  });
  expect(requests[1]).toStrictEqual(requests[0]);
  expect(queryButton(retryLabel)).toBeNull();
  const body = chatEventNormalSendBodySchema.parse(requests[0]);
  events.push(promptEvent({ id: body.clientEventId!, seqId: 1, text: prompt }));
  gate.resolve();
  publishRunUpdate();
  await findButton("View usage");
  expect(screen.getAllByText(prompt)).toHaveLength(1);
  expect(queryButton(retryLabel)).toBeNull();
});

test("A delayed server event retires a failed message without a resend", async () => {
  const events: MockChatEventInput[] = [];
  installRunChat({ chatEvents: events });
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    const body = chatEventNormalSendBodySchema.parse(await request.json());
    events.push(
      promptEvent({ id: body.clientEventId!, seqId: 1, text: prompt }),
    );
    return HttpResponse.error();
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText(prompt);
  await findButton(retryLabel);
  publishRunUpdate();
  await findButton("View usage");
  expect(queryButton(retryLabel)).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
});

test("A failed first prompt retries inside the same new chat and remains retryable on another failure", async () => {
  const threads: string[] = [];
  installRunChat({
    onThreadCreate: ({ clientThreadId }) => {
      threads.push(clientThreadId!);
    },
  });
  const requests: unknown[] = [];
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    requests.push(await request.json());
    return HttpResponse.error();
  });
  await setupPage({ context, path: NEW_CHAT_PATH });
  await sendText(prompt);
  click(await findButton(retryLabel));
  await waitFor(() => {
    return expect(requests).toHaveLength(2);
  });
  await findButton(retryLabel);
  expect(requests[1]).toStrictEqual(requests[0]);
  expect(threads).toStrictEqual([
    chatEventNormalSendBodySchema.parse(requests[0]).threadId,
  ]);
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
});

test("A lost thread creation response retries the same thread before sending its first prompt", async () => {
  const creations: unknown[] = [];
  const sent = context.mocks.deferred<string | undefined>();
  installRunChat({
    onSendRequest: (body) => {
      return sent.resolve(body.threadId);
    },
  });
  context.mocks.http.post("*/api/chat-threads", async ({ request }) => {
    const body: unknown = await request.json();
    creations.push(body);
    if (creations.length === 1) {
      return HttpResponse.error();
    }
    if (!body || typeof body !== "object" || !("clientThreadId" in body)) {
      throw new Error("Missing thread identity");
    }
    return HttpResponse.json(
      {
        id: body.clientThreadId,
        title: null,
        createdAt: "2026-03-10T00:00:00Z",
        selectedModel: "claude-sonnet-5",
        serviceTier: null,
      },
      { status: 201 },
    );
  });
  await setupPage({ context, path: NEW_CHAT_PATH });
  await sendText(prompt);
  const retry = await findButton(retryLabel);
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(sent.settled()).toBeFalsy();
  click(retry);
  await waitFor(() => {
    return expect(sent.settled()).toBeTruthy();
  });
  expect(creations).toHaveLength(2);
  expect(creations[1]).toStrictEqual(creations[0]);
  expect(creations[0]).toMatchObject({ clientThreadId: await sent.promise });
});

test("A late HTTP error cannot put an already confirmed prompt back into retry", async () => {
  const events: MockChatEventInput[] = [];
  installRunChat({ chatEvents: events });
  const response = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    const body = chatEventNormalSendBodySchema.parse(await request.json());
    events.push(
      promptEvent({ id: body.clientEventId!, seqId: 1, text: prompt }),
    );
    received.resolve();
    await response.promise;
    return HttpResponse.json(
      { error: { code: "UNAVAILABLE", message: "Late gateway error" } },
      { status: 503 },
    );
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText(prompt);
  await received.promise;
  publishRunUpdate();
  await findButton("View usage");
  response.resolve();
  await screen.findByText("Late gateway error");
  expect(queryButton(retryLabel)).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
});

test("chat-upload-metadata-001 the sidebar opens the current file when the message snapshot has an outdated type", async () => {
  const file = attachment("report.pdf", "application/pdf");
  serveUploaded(context, [file]);
  await conversation(context, {
    chatEvents: [
      userRow(
        fileParts([
          { ...file, filename: "notes.txt", contentType: "text/plain" },
        ]),
      ),
    ],
    artifacts: [uploadedArtifact(file)],
  });
  click(await findAction("button", "Open text preview for notes.txt"));
  const side = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(side).findByTitle("report.pdf preview"),
  ).resolves.toBeVisible();
  expect(queryAction("button", "Share artifact", side)).toBeNull();
});
