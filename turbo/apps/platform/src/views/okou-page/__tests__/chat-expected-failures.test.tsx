import { findFastControl } from "./chat-message-experience-test-helpers.ts";
// @vitest-environment-options {"url":"https://app.okou.ai"}
import { initSentry } from "../../../lib/sentry.ts";
import { screen } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

// @vitest-environment-options {"url":"https://app.okou.ai"}

const context = testContext();

test("chat-expected-failures-001 a headerless client upgrade response during chat startup aborts and reloads", async () => {
  const reload = vi.spyOn(window.location, "reload");
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  context.mocks.http.get("*/api/chat-threads/:threadId/event-rows", () => {
    return HttpResponse.json(
      {
        error: { code: "CLIENT_UPGRADE_REQUIRED", message: "Update required" },
      },
      { status: 426 },
    );
  });
  await expect(setupPage({ context, path: RUN_PATH })).rejects.toMatchObject({
    name: "AbortError",
  });
  expect(reload).toHaveBeenCalledTimes(1);
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
});

function microphonePermission(state: PermissionState | "unsupported") {
  const query = vi.spyOn(navigator.permissions, "query");
  if (state === "unsupported") {
    query.mockRejectedValueOnce(new TypeError("Unknown permission name"));
    return;
  }
  query.mockResolvedValueOnce(
    Object.assign(new EventTarget(), {
      name: "microphone",
      state,
      onchange: null,
    }),
  );
}

test.each([
  ["Permission dismissed", "prompt"],
  ["Permission denied", "denied"],
  ["Recording permission denied by user", "unsupported"],
] as const)(
  "chat-expected-failures-003 %s keeps the draft and allows retry without an error report",
  async (message, state) => {
    const sentry = context.mocks.sentry();
    initSentry();
    context.mocks.browser.voiceInput({ rms: 0.3 });
    const denial = new DOMException(message, "NotAllowedError");
    vi.spyOn(navigator.mediaDevices, "getUserMedia").mockRejectedValueOnce(
      denial,
    );
    microphonePermission(state);
    const reporter = vi.spyOn(console, "error");
    mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
    await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, "Keep the field notes");
    click(await findFastControl("button", "Voice input"));
    const guidance = await screen.findByText(
      "Microphone access was denied. Allow microphone access and try again.",
    );
    expect(editor).toHaveTextContent("Keep the field notes");
    click(await findFastControl("button", "Voice input"));
    await findFastControl("button", "Send recording");
    expect(guidance).not.toBeInTheDocument();
    expect(reporter.mock.calls.flat()).not.toContain(denial);
    expect(sentry.reports).toStrictEqual([]);
  },
);

test.each(["NotFoundError", "NotReadableError", "NotAllowedError"])(
  "A microphone failure with access granted (%s) is reported and leaves the draft intact",
  async (name) => {
    const sentry = context.mocks.sentry();
    initSentry();
    context.mocks.browser.voiceInput({ rms: 0.3 });
    microphonePermission("granted");
    const failure = new DOMException("Microphone unavailable", name);
    vi.spyOn(navigator.mediaDevices, "getUserMedia").mockRejectedValueOnce(
      failure,
    );
    mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
    await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, "Keep the field notes");
    click(await findFastControl("button", "Voice input"));
    await screen.findByText("Could not start recording.");
    expect(editor).toHaveTextContent("Keep the field notes");
    expect(sentry.reports).toStrictEqual([
      expect.objectContaining({ type: "exception", error: failure }),
    ]);
  },
);

test.each(["AbortError", "NotReadableError", "NotAllowedError"])(
  "A waveform startup %s releases the microphone and preserves the message",
  async (name) => {
    const stopped = vi.fn<() => void>();
    const closed = vi.fn<() => void>();
    context.mocks.browser.voiceInput({
      rms: 0.3,
      onTrackStop: stopped,
      onAudioContextClose: closed,
    });
    vi.spyOn(AudioContext.prototype, "createAnalyser").mockImplementationOnce(
      () => {
        throw new DOMException("Waveform unavailable", name);
      },
    );
    mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
    await setupPage({ context, path: RUN_PATH });
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, "Draft before recording");
    click(await findFastControl("button", "Voice input"));
    await screen.findByText("Could not start recording.");
    expect(stopped).toHaveBeenCalledOnce();
    expect(closed).toHaveBeenCalledTimes(2);
    expect(editor).toHaveTextContent("Draft before recording");
  },
);

test("A failed transcript load offers refresh instead of an empty conversation", async () => {
  const reload = vi.spyOn(window.location, "reload");
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  context.mocks.http.get("*/api/chat-threads/:threadId/event-rows", () => {
    return HttpResponse.json(
      { error: { code: "SERVICE_UNAVAILABLE", message: "Unavailable" } },
      { status: 503 },
    );
  });
  const page = await startPage({ context, path: RUN_PATH });
  await expect(page.ready).rejects.toMatchObject({ status: 503 });
  await screen.findByText("Loading failed");
  click(await findFastControl("button", "Refresh"));
  expect(reload).toHaveBeenCalledTimes(1);
});
