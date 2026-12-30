import { findFastControl } from "./chat-message-experience-test-helpers.ts";
// @vitest-environment-options {"url":"https://app.okou.ai"}
import { initSentry } from "../../../lib/sentry.ts";
import { screen, waitFor } from "@testing-library/react";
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

test("chat-expected-failures-003 the user can retry a reported microphone denial without losing their notes", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.browser.voiceInput({ rms: 0.3 });
  const denial = new DOMException(
    "Recording permission denied by user",
    "NotAllowedError",
  );
  vi.spyOn(navigator.mediaDevices, "getUserMedia").mockRejectedValueOnce(
    denial,
  );
  const logged: unknown[][] = [];
  const reporter = vi.spyOn(console, "error");
  const original = reporter.getMockImplementation();
  reporter.mockImplementation((...args) => {
    if (
      args.includes(denial) ||
      args.some((value) => {
        return (
          typeof value === "string" &&
          /[Mm]icrophone|[Rr]ecording permission denied/.test(value)
        );
      })
    ) {
      logged.push(args);
    } else {
      original?.(...args);
    }
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  await fill(editor, "Keep the field notes");
  click(await findFastControl("button", "Voice input"));
  await screen.findByText(
    "Microphone access was denied. Allow microphone access and try again.",
  );
  expect(editor).toHaveTextContent("Keep the field notes");
  click(await findFastControl("button", "Voice input"));
  await findFastControl("button", "Send recording");
  expect(logged.flat()).toContain(denial);
  await waitFor(() => {
    expect(sentry.reports).toContainEqual(
      expect.objectContaining({ type: "exception", error: denial }),
    );
  });
});

test.each(["AbortError", "NotReadableError"])(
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
