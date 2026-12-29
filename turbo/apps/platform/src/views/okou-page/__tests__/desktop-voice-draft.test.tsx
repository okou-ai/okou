import { act, screen, waitFor } from "@testing-library/react";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockPrivateUrlSequence } from "./chat-attachment-test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
} from "./chat-capability-test-helpers.ts";
import { findEnabledButton } from "./chat-run-test-fixtures.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";

const context = testContext();

test("hiding Mac chat stops the microphone and keeps the entire draft until Send", async () => {
  const mac = desktop();
  const page = context.mocks.browser.visibilityState("visible");
  const fileId = crypto.randomUUID();
  const submitted: unknown[] = [];
  const uploads: (number | undefined)[] = [];
  const stopped = vi.fn<() => void>();
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Ready for voice messages."),
    onSend: (body) => {
      submitted.push(body.userMessage);
    },
  });
  mockPrivateUrlSequence(context, {
    [fileId]: ["https://private-files.example/recording.ogg"],
  });
  context.mocks.api(uploadsContract.voice, ({ body, respond }) => {
    uploads.push(body.samples);
    return respond(200, {
      offset: body.offset + body.packets.length,
      ...(body.samples === undefined ? {} : { fileId, size: 960 }),
    });
  });
  // The worklet's final partial buffer crosses the five-second upload boundary.
  context.mocks.browser.voiceInput({
    rms: 0.2,
    opus: true,
    onTrackStop: stopped,
    onPcmCapture(emit) {
      emit(new Float32Array(19 * 4096));
    },
    finalPcmSamples: new Float32Array(2304),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.ComposerVoiceOnly]: true },
  });
  await screen.findByText("Ready for voice messages.");
  click(await findEnabledButton("Voice input"));
  await findEnabledButton("Send recording");

  // An occluded Mac window can report a hidden document while still open.
  act(() => {
    page.changeTo("hidden");
  });
  expect(stopped).not.toHaveBeenCalled();
  act(() => {
    page.changeTo("visible");
    mac.setWindowVisible(false);
  });
  expect(stopped).toHaveBeenCalledTimes(1);
  await screen.findByText("Your recording is saved.");
  act(() => {
    mac.setWindowVisible(true);
  });
  const send = await findEnabledButton("Send recording");
  expect(uploads).toStrictEqual([]);
  expect(submitted).toStrictEqual([]);
  click(send);
  await waitFor(() => {
    expect(submitted).toStrictEqual([
      { version: 1, parts: [{ type: "voice", clips: [{ fileId }] }] },
    ]);
  });
  expect(uploads).toStrictEqual([undefined, 80_128]);
});

test("a late microphone grant cannot start capture after Mac chat is hidden and reopened", async () => {
  const mac = desktop();
  const permission = context.mocks.deferred<void>();
  const stopped = vi.fn<() => void>();
  const capture = vi.fn<() => void>();
  context.mocks.browser.voiceInput({
    rms: 0.2,
    getUserMediaReady: permission.promise,
    onTrackStop: stopped,
    onPcmCapture: capture,
  });
  const request = vi.spyOn(navigator.mediaDevices, "getUserMedia");
  await setupPage({ context, path: "/" });
  click(await findEnabledButton("Voice input"));
  await waitFor(() => {
    expect(request).toHaveBeenCalledTimes(1);
  });
  act(() => {
    mac.setWindowVisible(false);
    mac.setWindowVisible(true);
    permission.resolve();
  });
  await findEnabledButton("Voice input");
  expect(stopped).toHaveBeenCalledTimes(1);
  expect(capture).not.toHaveBeenCalled();
});

async function hidePageWhileRecording() {
  const page = context.mocks.browser.visibilityState("visible");
  const stopped = vi.fn<() => void>();
  context.mocks.browser.voiceInput({ rms: 0.2, onTrackStop: stopped });
  await setupPage({ context, path: "/" });
  click(await findEnabledButton("Voice input"));
  await findEnabledButton("Transcribe");
  act(() => {
    page.changeTo("hidden");
  });
  return stopped;
}

test("older Mac clients save the draft when the document becomes hidden", async () => {
  vi.stubGlobal("okouDesktop", {
    ...desktop(),
    onWindowVisibilityChange: undefined,
  });
  const stopped = await hidePageWhileRecording();
  expect(stopped).toHaveBeenCalledTimes(1);
  await screen.findByText("Your recording is saved.");
});

test("switching browser tabs keeps web recording active", async () => {
  const stopped = await hidePageWhileRecording();
  expect(stopped).not.toHaveBeenCalled();
  await findEnabledButton("Discard recording");
});
