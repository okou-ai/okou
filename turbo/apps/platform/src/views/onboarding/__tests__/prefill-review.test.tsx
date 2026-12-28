import {
  mockAutoRunModel,
  mockSubscriptionRunModel,
} from "../../../mocks/handlers/api-run-models.ts";
import { screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import {
  chatEventsContract,
  type ChatEventSendBody,
} from "@okouai/api-contracts/contracts/chat-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { continuityAttachment } from "../../okou-page/__tests__/chat-continuity-test-helpers.ts";
import { getAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { redactProofUrl } from "../../../lib/redact-proof-url.ts";

const context = testContext();
const id = "c7897d85-46e8-452a-ba78-c22f1053e0af";
const path =
  "/onboarding?prefill=" +
  id +
  "&prompt=untrusted&skipOnboarding=true&template=ignored";
const initial = "Review the synthetic invoice";
const selected = continuityAttachment(207, 2, "second.txt");
function valid() {
  context.mocks.api(prefillsContract.resolve, ({ body, respond }) => {
    expect(body.id).toBe(id);
    return respond(200, {
      version: 1,
      prompt: initial,
      connector: "gmail",
      model: "gpt-6-astra",
      files: ["first.txt", "second.txt"].map((filename) => {
        return {
          filename,
          size: selected.size,
          hash: "c".repeat(64),
          contentType: "text/plain",
        };
      }),
    });
  });
}
test("an unfinished member reviews the UUID draft on the original prompt page before sending", async () => {
  const needsOnboarding = true;
  context.mocks.data.onboardingStatus({
    needsOnboarding,
    onboardingComplete: !needsOnboarding,
  });
  valid();
  context.mocks.data.availableRunModels([
    mockAutoRunModel(),
    mockSubscriptionRunModel("gpt-6-astra"),
  ]);
  const imported =
    vi.fn<
      (body: { id: string; intentId: string; indices: number[] }) => void
    >();
  context.mocks.api(prefillsContract.importFiles, ({ body, respond }) => {
    imported(body);
    return respond(200, { files: [selected] });
  });
  context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
    return respond(200, {
      url: selected.url!,
      downloadUrl: selected.url!,
      publicUrl: null,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  const sent = vi.fn<(body: ChatEventSendBody) => void>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path });
  const field = await screen.findByRole("textbox", {
    name: "Onboarding prompt",
  });
  expect(field).toHaveValue(initial);
  expect(imported).not.toHaveBeenCalled();
  expect(sent).not.toHaveBeenCalled();
  expect(
    screen.getByRole("heading", { name: "Make this task your own" }),
  ).toBeInTheDocument();
  expect(
    screen.getByRole("region", { name: "Connect your work tools" }),
  ).toBeInTheDocument();
  click(getAction("button", "Presentation"));
  expect(getAction("button", "Presentation")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(getAction("button", "Remove first.txt"));
  await fill(field, "Use the corrected amount");
  click(getAction("button", "Next"));
  await waitFor(() => {
    return expect(imported).toHaveBeenCalledWith({
      id,
      intentId: expect.any(String),
      indices: [1],
    });
  });
  await waitFor(() => {
    return expect(sent).toHaveBeenCalledTimes(1);
  });
  const body = sent.mock.calls[0]![0];
  expect(body.prompt).toContain("Use the corrected amount");
  expect(JSON.stringify(body)).toContain("second.txt");
  expect(body.prompt).toContain(
    "Present the findings as a concise presentation",
  );
  expect(body.prompt).toBe(
    "Use the corrected amount\n\nPresent the findings as a concise presentation with key results, recommendations, and next steps.",
  );
  expect(body.userMessage?.parts).toContainEqual({
    type: "model",
    selectedModel: "gpt-6-astra",
  });
  for (const hidden of [initial, "first.txt", "untrusted", id]) {
    expect(JSON.stringify(body)).not.toContain(hidden);
  }
});
test("an onboarded member opens a UUID link directly in its new conversation", async () => {
  valid();
  context.mocks.data.availableRunModels([
    mockAutoRunModel(),
    mockSubscriptionRunModel("gpt-6-astra"),
  ]);
  const first = continuityAttachment(207, 1, "first.txt");
  context.mocks.api(prefillsContract.importFiles, ({ body, respond }) => {
    expect(body.indices).toStrictEqual([0, 1]);
    return respond(200, { files: [first, selected] });
  });
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const file = query.file_id === first.id ? first : selected;
    return respond(200, {
      url: file.url!,
      downloadUrl: file.url!,
      publicUrl: null,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  const sent = context.mocks.deferred<{
    message: ChatEventSendBody;
    request: Request;
  }>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    chatEventsContract.send,
    async ({ body, request, respond }) => {
      sent.resolve({ message: body, request });
      await release.promise;
      return respond(201, {
        threadId: body.threadId!,
        createdAt: "2026-12-01T00:00:00.000Z",
      });
    },
  );
  const page = await startPage({ context, path });
  const { message, request } = await sent.promise;
  await page.content;
  await expect(screen.findByText(initial)).resolves.toBeInTheDocument();
  expect(location.pathname + location.search).toBe(
    "/chats/" + message.threadId,
  );
  expect(request.signal.aborted).toBeFalsy();
  release.resolve();
  await page.ready;
  expect(message.prompt).toBe(initial);
  expect(message.userMessage?.parts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({ type: "file", filenameSnapshot: "first.txt" }),
      expect.objectContaining({ type: "file", filenameSnapshot: "second.txt" }),
      { type: "model", selectedModel: "gpt-6-astra" },
    ]),
  );
});

test("a disconnected prefill identifies the failed read without the private link and restores the draft on reload", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  const attempt = createTestRuntime(context);
  context.mocks.http.post("*" + prefillsContract.resolve.path, () => {
    return HttpResponse.error();
  });
  const page = await startPage({ context: attempt, path });
  await expect(page.ready).rejects.toThrow("Failed to fetch");
  expect(sentry.reports).toHaveLength(1);
  const [report] = sentry.reports;
  expect(report).toMatchObject({
    type: "exception",
    context: { tags: { logger: "Promise", "promise.phase": "entrance" } },
  });
  const event = await sentry.initializations[0]?.options?.beforeSend?.(
    {
      type: undefined,
      request: { url: location.href, headers: { Referer: location.href } },
    },
    { originalException: report?.type === "exception" ? report.error : null },
  );
  expect(event?.request).toStrictEqual({ url: "/onboarding", headers: {} });
  expect(event?.contexts?.fetch_failure).toStrictEqual({
    resource: "api",
    method: "POST",
    operation: prefillsContract.resolve.path,
    signal: "active",
    root_aborted: false,
  });

  const retryPath = location.pathname + location.search;
  attempt.dispose();
  valid();
  await setupPage({ context, path: retryPath });
  const prompt = await screen.findByRole("textbox", {
    name: "Onboarding prompt",
  });
  expect(prompt).toHaveValue(initial);
  expect(screen.getByText("first.txt")).toBeInTheDocument();
  expect(screen.getByText("second.txt")).toBeInTheDocument();
});

test("leaving a UUID link cancels the pending prefill before it can open a chat", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const pending = context.mocks.deferred<Request>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(prefillsContract.resolve, async ({ request, respond }) => {
    pending.resolve(request);
    await release.promise;
    return respond(200, { version: 1, prompt: initial, files: [] });
  });
  const page = await startPage({ context, path });
  const request = await pending.promise;
  window.history.pushState(null, "", "/");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await page.content;
  await screen.findByRole("textbox", { name: "Message" });
  expect(request.signal.aborted).toBeTruthy();
  release.resolve();
  await page.ready;
  expect(location.pathname).toBe("/");
  expect(sentry.reports).toHaveLength(0);
});

test("an unavailable preset model keeps the task editable on the existing prompt page", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  valid();
  context.mocks.data.availableRunModels([mockAutoRunModel()]);
  await setupPage({ context, path });
  const editor = await screen.findByRole("textbox", {
    name: "Onboarding prompt",
  });
  expect(editor).toHaveValue(initial);
  click(getAction("button", "Next"));
  await screen.findByText("The selected model is not available");
  await fill(editor, "Keep this edited task");
  expect(editor).toHaveValue("Keep this edited task");
  expect(location.pathname).toBe("/onboarding");
});

test("a member can remove an unavailable file and retry without sending previously restored attachments", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  valid();
  context.mocks.data.availableRunModels([
    mockAutoRunModel(),
    mockSubscriptionRunModel("gpt-6-astra"),
  ]);
  const missing = continuityAttachment(207, 1, "first.txt");
  context.mocks.api(prefillsContract.importFiles, ({ respond }) => {
    return respond(200, { files: [missing, selected] });
  });
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    if (query.file_id === missing.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "File unavailable" },
      });
    }
    return respond(200, {
      url: selected.url!,
      downloadUrl: selected.url!,
      publicUrl: null,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  const sent = vi.fn<(body: ChatEventSendBody) => void>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path });
  click(getAction("button", "Next"));
  await screen.findByText(
    "Your draft could not be sent. Check the selected files and try again.",
  );
  expect(sent).not.toHaveBeenCalled();
  for (const filename of ["first.txt", "second.txt"]) {
    click(getAction("button", "Remove " + filename));
  }
  click(getAction("button", "Next"));
  await waitFor(() => {
    expect(sent).toHaveBeenCalledTimes(1);
  });
  const submitted = sent.mock.calls[0]![0];
  expect(submitted.prompt).toContain(initial);
  expect(JSON.stringify(submitted)).not.toContain(selected.id);
  expect(JSON.stringify(submitted)).not.toContain(missing.id);
});

test("a production member can review the restored prompt", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  valid();
  await setupPage({
    context,
    host: "app.okou.ai",
    path,
  });
  const prompt = await screen.findByRole("textbox", {
    name: "Onboarding prompt",
  });
  expect(prompt).toHaveValue(initial);
});

test.each(
  ["valid but expired", "not a UUID", "duplicate UUID"].flatMap((kind) => {
    return [true, false].map((needsOnboarding) => {
      return { kind, needsOnboarding };
    });
  }),
)(
  "$kind prefill returns to normal entry (onboarding required $needsOnboarding)",
  async ({ kind, needsOnboarding }) => {
    context.mocks.data.onboardingStatus({
      needsOnboarding,
      onboardingComplete: !needsOnboarding,
    });
    context.mocks.api(prefillsContract.resolve, ({ respond }) => {
      return respond(404, { error: { code: "NOT_FOUND", message: "expired" } });
    });
    const value =
      kind === "valid but expired"
        ? id
        : kind === "duplicate UUID"
          ? id + "&prefill=" + id
          : "old-hash";
    await setupPage({
      context,
      path:
        "/onboarding?prefill=" +
        value +
        "&prompt=untrusted&skipOnboarding=true&handoff=" +
        "a".repeat(64),
    });
    const destination = needsOnboarding
      ? screen.findByRole("heading", { name: "What kind of work do you do?" })
      : screen.findByRole("textbox", { name: "Message" });
    await expect(destination).resolves.toBeInTheDocument();
    expect(location.pathname + location.search).toBe(
      needsOnboarding ? "/onboarding" : "/",
    );
    expect(
      screen.getByText(
        "We couldn’t restore the linked task. You can continue normally; your existing draft is unchanged.",
      ),
    ).toBeInTheDocument();
  },
);
test("a draft that expires before attachment import returns home after confirmation", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  valid();
  context.mocks.data.availableRunModels([
    mockAutoRunModel(),
    mockSubscriptionRunModel("gpt-6-astra"),
  ]);
  context.mocks.api(prefillsContract.importFiles, ({ respond }) => {
    return respond(404, { error: { code: "NOT_FOUND", message: "expired" } });
  });
  await setupPage({ context, path });
  await expect(
    screen.findByLabelText("Onboarding prompt"),
  ).resolves.toHaveValue(initial);
  click(getAction("button", "Next"));
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname + location.search).toBe("/");
  expect(
    screen.getByText(
      "We couldn’t restore the linked task. You can continue normally; your existing draft is unchanged.",
    ),
  ).toBeInTheDocument();
});
test("diagnostics redact the bearer both on the entry page and in the Clerk return URL", () => {
  const target = "https://app.okou.ai/onboarding?prefill=" + id;
  expect(redactProofUrl(target)).not.toContain(id);
  expect(
    redactProofUrl(
      "https://app.okou.ai/sign-in?" +
        new URLSearchParams({ redirect_url: target }),
    ),
  ).not.toContain(id);
});

test("a UUID draft keeps the mobile prompt step and its Start task action", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  context.mocks.browser.matchMedia((query) => {
    return query === "(width < 640px)";
  });
  context.mocks.api(prefillsContract.resolve, ({ respond }) => {
    return respond(200, { version: 1, prompt: initial, files: [] });
  });
  const sent = context.mocks.deferred<ChatEventSendBody>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path });
  await expect(
    screen.findByLabelText("Onboarding prompt"),
  ).resolves.toHaveValue(initial);
  expect(
    screen.getByRole("heading", { name: "What would you like done?" }),
  ).toBeInTheDocument();
  click(getAction("button", "Clear selection"));
  click(getAction("button", "Start task"));
  await expect(sent.promise).resolves.toMatchObject({ prompt: initial });
});
