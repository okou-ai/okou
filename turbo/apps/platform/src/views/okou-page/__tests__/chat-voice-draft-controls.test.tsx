import {
  act,
  waitFor,
  screen,
  fireEvent,
  within,
} from "@testing-library/react";
import { HttpResponse } from "msw";
import { test, expect, vi } from "vitest";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import {
  click,
  setupPage,
  queryAllByRoleFast,
  fill,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import { mockNow, now } from "../../../lib/time.ts";
import {
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
} from "./chat-run-test-fixtures.ts";
import {
  createChatCapabilityHelpers,
  RUN_PATH,
  completedConversation,
} from "./chat-capability-test-helpers.ts";
import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import {
  ATTACHMENT_THREAD_ID,
  findNamedButton,
  mockAttachmentChat,
  mockPrivateUrlSequence,
  userMessage,
} from "./chat-attachment-test-helpers.ts";

const context = testContext();

vi.hoisted(() => {
  window.location.href = "https://app.okou.ai/";
});

test("denying microphone permission releases the Opus encoder before the next recording", async () => {
  const closed = vi.fn<() => void>();
  context.mocks.browser.voiceInput({
    opus: true,
    microphoneDenied: true,
    onEncoderClose: closed,
  });
  await setupPage({ context, path: "/" });
  click(await findEnabledControl("Voice input"));
  await waitFor(() => {
    expect(closed).toHaveBeenCalledTimes(1);
  });
  await expect(findEnabledControl("Voice input")).resolves.toBeEnabled();
});

test("stopping releases the microphone even when the last audio chunk cannot be stored", async () => {
  context.mocks.sentry();
  setupSentryLogger();
  const stopped = vi.fn<() => void>();
  context.mocks.browser.voiceInput({ rms: 0.2, onTrackStop: stopped });
  await setupPage({ context, path: "/" });
  click(await findEnabledControl("Voice input"));
  const stop = await findEnabledControl("Send recording");
  const failed = vi.fn<() => void>();
  context.mocks.browser.failNextIndexedDbAdd(failed);
  click(stop);
  await waitFor(() => {
    expect(failed).toHaveBeenCalledOnce();
    expect(stopped).toHaveBeenCalledWith();
  });
});

test("chat-capability-voice-draft-loading-001 the tray opens with the microphone, the first real PCM buffer enables Send recording and neither buffer is lost", async () => {
  const connected = context.mocks.deferred<(data: Float32Array) => void>();
  const uploaded = context.mocks.deferred<ArrayBuffer>();
  const microphoneStopped = context.mocks.deferred<void>();
  context.mocks.browser.voiceInput({
    rms: 0.25,
    onTrackStop: () => {
      microphoneStopped.resolve();
    },
    onPcmCapture: (emit) => {
      return connected.resolve(emit);
    },
    finalPcmSamples: new Float32Array(0),
  });
  const fileId = "b0000000-0000-4000-a000-000000000625";
  mockVoiceUploads([fileId]);
  context.mocks.http.put(
    `https://storage.example.test/${fileId}`,
    async ({ request }) => {
      uploaded.resolve(await request.arrayBuffer());
      return new HttpResponse(null, { status: 200 });
    },
  );
  await setupPage({ context, path: "/" });
  const start = await findAction("button", "Voice input");
  await waitFor(() => {
    return expect(start).toBeEnabled();
  });
  click(start);
  await waitFor(() => {
    return expect(connected.settled()).toBeTruthy();
  });
  const emit = await connected.promise;
  // The tray and its baseline strip appear while the microphone opens.
  await expect(
    screen.findByText("Opening microphone..."),
  ).resolves.toBeInTheDocument();
  await expect(findAction("button", "Send recording")).resolves.toBeDisabled();
  expect(document.querySelector("[data-voice-level-waveform]")).toBeVisible();
  act(() => {
    return emit(new Float32Array(0));
  });
  await expect(findAction("button", "Send recording")).resolves.toBeDisabled();
  expect(screen.getByText("Opening microphone...")).toBeInTheDocument();
  act(() => {
    return emit(new Float32Array(4096).fill(0.25));
  });
  const stop = await findEnabledControl("Send recording");
  expect(screen.queryByText("Opening microphone...")).toBeNull();
  expect(document.querySelector("[data-voice-level-waveform]")).toBeVisible();
  act(() => {
    return emit(new Float32Array(4096).fill(-0.25));
  });
  click(stop);
  await waitFor(() => {
    return expect(uploaded.settled()).toBeTruthy();
  });
  const bytes = await uploaded.promise;
  expect(microphoneStopped.settled()).toBeTruthy();
  const samples = new Int16Array(bytes, 44);
  expect(samples).toHaveLength(8192);
  expect(
    samples.slice(0, 4096).every((n) => {
      return Math.abs(n - 8192) <= 1;
    }),
  ).toBeTruthy();
  expect(
    samples.slice(4096).every((n) => {
      return Math.abs(n + 8192) <= 1;
    }),
  ).toBeTruthy();
});

function queryControl(name: string): HTMLElement | undefined {
  return queryAllByRoleFast("button").find((button) => {
    return (
      (button.getAttribute("aria-label") ?? button.textContent?.trim()) === name
    );
  });
}

async function findEnabledControl(name: string): Promise<HTMLElement> {
  return await waitFor(() => {
    const control = queryControl(name);
    expect(control).toBeEnabled();
    return control as HTMLElement;
  });
}

/** Starts recording and returns the microphone's PCM feed. */
async function startRecording(
  onTrackStop?: () => void,
): Promise<(samples: Float32Array) => void> {
  const microphone: { emit?: (samples: Float32Array) => void } = {};
  context.mocks.browser.voiceInput({
    rms: 0.2,
    onTrackStop,
    onPcmCapture(emit) {
      microphone.emit = emit;
    },
  });
  await setupPage({ context, path: "/" });
  click(await findEnabledControl("Voice input"));
  const emit = await waitFor(() => {
    if (!microphone.emit) {
      throw new Error("Expected the microphone to capture audio");
    }
    return microphone.emit;
  });
  act(() => {
    emit(new Float32Array(4096).fill(0.25));
  });
  await findEnabledControl("Send recording");
  return emit;
}

test("A failed write stops the microphone and keeps the audio already saved without waiting for Stop", async () => {
  const stopped = vi.fn<() => void>();
  const emit = await startRecording(stopped);
  context.mocks.browser.indexedDbUnavailable();
  act(() => {
    emit(new Float32Array(4096).fill(0.25));
  });

  await findEnabledControl("Remove voice draft");
  expect(stopped).toHaveBeenCalledOnce();
});

test("Discarding during a stalled upload lets the user record again before server cleanup finishes", async () => {
  const microphone: {
    captures: number;
    emit?: (samples: Float32Array) => void;
  } = { captures: 0 };
  const staged = context.mocks.deferred<string>();
  const discarded = context.mocks.deferred<string>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(uploadsContract.voice, async ({ body, respond }) => {
    if (body.discard) {
      discarded.resolve(body.recordingId);
      await release.promise;
      return respond(200, { offset: 0 });
    }
    staged.resolve(body.recordingId);
    await release.promise;
    return respond(200, { offset: body.packets.length });
  });
  context.mocks.browser.voiceInput({
    opus: true,
    rms: 0.2,
    onPcmCapture(emit) {
      microphone.captures += 1;
      microphone.emit = emit;
    },
  });
  await setupPage({ context, path: "/" });
  click(await findEnabledControl("Voice input"));
  await waitFor(() => {
    expect(microphone.captures).toBe(1);
  });
  act(() => {
    microphone.emit?.(new Float32Array(80_000).fill(0.25));
  });

  await waitFor(() => {
    expect(staged.settled()).toBeTruthy();
  });
  click(await findEnabledControl("Discard recording"));
  await waitFor(() => {
    expect(discarded.settled()).toBeTruthy();
  });
  await expect(discarded.promise).resolves.toBe(await staged.promise);

  // Nothing is left to restore: the next start records afresh instead of
  // reopening the discarded audio.
  click(await findEnabledControl("Voice input"));
  await waitFor(() => {
    expect(microphone.captures).toBe(2);
  });
  release.resolve();
  expect(screen.queryByText("Your recording is saved.")).toBeNull();
  act(() => {
    microphone.emit?.(new Float32Array(4096).fill(0.25));
  });
  await expect(
    findEnabledControl("Send recording"),
  ).resolves.toBeInTheDocument();
});

test.each(["acknowledged", "lost", "rejected"] as const)(
  "voice-draft-opus-001 sends the full recording after a %s first PATCH response",
  async (outcome) => {
    const fileId = "b0000000-0000-4000-a000-000000000619";
    const requests: unknown[] = [];
    const first = context.mocks.deferred<string>();
    createChatCapabilityHelpers(context).installCapabilityChat({
      events: completedConversation("Ready for Opus."),
    });
    mockPrivateUrlSequence(context, {
      [fileId]: ["https://private-files.example/recording.ogg"],
    });
    context.mocks.browser.voiceInput({
      opus: true,
      rms: 0.2,
      onPcmCapture(emit) {
        emit(new Float32Array(80_000));
      },
      finalPcmSamples: new Float32Array(0),
    });
    context.mocks.http.patch(
      "*" + uploadsContract.voice.path,
      async ({ request }) => {
        const body = uploadsContract.voice.body.parse(await request.json());
        requests.push(body);
        if (requests.length === 1) {
          first.resolve(body.recordingId);
          if (outcome === "lost") {
            return HttpResponse.error();
          }
          if (outcome === "rejected") {
            return HttpResponse.json(
              { error: { code: "FORBIDDEN", message: "Upload denied" } },
              { status: 403 },
            );
          }
        }
        return HttpResponse.json({
          offset: body.offset + body.packets.length,
          ...(body.samples === undefined ? {} : { fileId, size: 960 }),
        });
      },
    );
    await setupPage({
      context,
      path: RUN_PATH,
    });
    await screen.findByText("Ready for Opus.");
    click(await findEnabledButton("Voice input"));
    const send = await findEnabledButton("Send recording");
    await waitFor(() => {
      expect(first.settled()).toBeTruthy();
    });
    const recordingId = await first.promise;
    const prefix = {
      recordingId,
      offset: 0,
      packets: Array.from({ length: 250 }, () => {
        return "+P/+";
      }),
    };
    expect(requests).toStrictEqual([prefix]);
    expect(queryAction("button", "Play voice message")).toBeNull();
    click(send);
    if (outcome === "rejected") {
      await screen.findByText("Your recording is saved.");
      click(await findEnabledButton("Send recording"));
    }
    await findAction("button", "Play voice message");
    const tail = {
      recordingId,
      offset: 250,
      packets: ["+P/+"],
      samples: 80_000,
    };
    expect(requests).toStrictEqual(
      outcome === "acknowledged" ? [prefix, tail] : [prefix, prefix, tail],
    );
  },
);

test("voice-draft-audio-015 sends the recorded worklet samples as a playable voice-only message", async () => {
  const fileId = "b0000000-0000-4000-a000-000000000611";
  const uploadUrl = "https://storage.example.test/private-voice";
  mockPrivateUrlSequence(context, {
    [fileId]: ["https://private-files.example/recording.wav"],
  });
  const filename = "Voice recording.wav";
  const url = new URL(artifactReferencePath(fileId, filename), location.origin)
    .href;
  const submitted: unknown[] = [];
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Ready for the recording."),
    onSend: (body) => {
      submitted.push(body.userMessage);
    },
  });
  const levels = [-1, -0.25, 0, 0.25, 1];
  context.mocks.browser.voiceInput({
    rms: 0.2,
    onPcmCapture(emit) {
      emit(Float32Array.from(levels));
    },
    finalPcmSamples: new Float32Array(0),
  });
  context.mocks.api(uploadsContract.preparePrivate, ({ body, respond }) => {
    expect(body.requirePrivateArtifact).toBeTruthy();
    expect(body.contentType).toBe("audio/wav");
    return respond(200, {
      id: fileId,
      filename,
      url,
      contentType: body.contentType,
      size: body.size,
      uploadUrl,
      uploadHeaders: {},
    });
  });
  const stored = context.mocks.deferred<Blob>();
  context.mocks.http.put(uploadUrl, async ({ request }) => {
    stored.resolve(await request.blob());
    return new HttpResponse(null, { status: 200 });
  });
  context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
    return respond(200, {
      id: body.id,
      filename,
      url,
      contentType: "audio/wav",
      size: 54,
    });
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Ready for the recording.");
  await screen.findByRole("textbox", { name: "Message" });
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Send recording"));
  const wav = await stored.promise;
  expect(wav.type).toBe("audio/wav");
  const bytes = await wav.arrayBuffer();
  const header = new TextDecoder().decode(bytes.slice(0, 12));
  expect(header.slice(0, 4)).toBe("RIFF");
  expect(header.slice(8)).toBe("WAVE");
  const pcm = new DataView(bytes);
  expect(pcm.getUint16(20, true)).toBe(1);
  expect(pcm.getUint16(34, true)).toBe(16);
  expect(pcm.getUint32(40, true)).toBe(levels.length * 2);
  expect(bytes.byteLength).toBe(44 + levels.length * 2);
  for (const [index, expected] of levels.entries()) {
    expect(pcm.getInt16(44 + 2 * index, true) / 32_768).toBeCloseTo(
      expected,
      4,
    );
  }
  await waitFor(() => {
    expect(submitted).toStrictEqual([
      { version: 1, parts: [{ type: "voice", clips: [{ fileId }] }] },
    ]);
  });
});

test.each(["interrupted", "expired"] as const)(
  "a 14-minute recording sends in one message after an %s upload",
  async (outcome) => {
    const first = context.mocks.deferred<void>();
    const resume = context.mocks.deferred<void>();
    const submitted = context.mocks.deferred<unknown>();
    const files = [crypto.randomUUID(), crypto.randomUUID()];
    const positions = new Map<string, number>();
    const lengths: number[] = [];
    const denied =
      outcome === "interrupted" ? context.mocks.deferred<void>() : undefined;
    createChatCapabilityHelpers(context).installCapabilityChat({
      events: completedConversation("Ready for continuous recording."),
      onSend: (body) => {
        submitted.resolve(body.userMessage);
      },
    });
    mockPrivateUrlSequence(
      context,
      Object.fromEntries(
        files.map((id) => {
          return [id, [`https://private-files.example/${id}.ogg`]];
        }),
      ),
    );
    context.mocks.api(uploadsContract.voice, async ({ body, respond }) => {
      if (!first.settled()) {
        first.resolve();
        await resume.promise;
        if (outcome === "expired") {
          return respond(409, {
            error: {
              code: "CONFLICT",
              message: "Recording upload position changed",
            },
          });
        }
      }
      const { recordingId, offset, packets, samples } = body;
      expect(offset).toBe(positions.get(recordingId) ?? 0);
      const end = offset + packets.length;
      if (
        denied &&
        !denied.settled() &&
        samples !== undefined &&
        lengths.length === 1
      ) {
        denied.resolve();
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Upload denied" },
        });
      }
      positions.set(recordingId, end);
      if (samples === undefined) {
        return respond(200, { offset: end });
      }
      expect(end).toBe(Math.ceil((samples + 104) / 320));
      lengths.push(samples);
      return respond(200, {
        offset: end,
        fileId: files[lengths.length - 1]!,
        size: end * 82,
      });
    });
    context.mocks.browser.voiceInput({
      opus: true,
      rms: 0.2,
      onPcmCapture(emit) {
        emit(new Float32Array(80_000));
        // Span more than one page of saved audio and cross a clip boundary
        // inside a delivery. The final partial worklet buffer arrives on Send.
        const chunk = new Float32Array(20 * 16_000);
        for (let i = 0; i < 41; i++) {
          emit(chunk);
        }
        emit(new Float32Array(15 * 16_000));
      },
      finalPcmSamples: new Float32Array(128),
    });
    mockNow(now() - 840_000, context.signal);
    await setupPage({ context, path: RUN_PATH });
    await screen.findByText("Ready for continuous recording.");
    click(await findEnabledButton("Voice input"));
    await first.promise;
    await screen.findByText(/^14:0\d$/u);
    click(await findEnabledButton("Send recording"));
    await screen.findByText("Sending recording…");
    resume.resolve();
    if (denied) {
      await denied.promise;
      await screen.findByText("Your recording is saved.");
      click(await findEnabledButton("Send recording"));
    }
    await expect(submitted.promise).resolves.toStrictEqual({
      version: 1,
      parts: [
        {
          type: "voice",
          clips: files.map((fileId) => {
            return { fileId };
          }),
        },
      ],
    });
    expect(lengths).toStrictEqual([600 * 16_000, 240 * 16_000 + 128]);
  },
);

test("A WAV voice message counts down its last minute in place of the clock", async () => {
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Ready for a long voice message."),
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  // The page clock places the recording's start 13 minutes 10 seconds ago,
  // less than a minute short of the voice message limit.
  mockNow(now() - 790_000, context.signal);

  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Ready for a long voice message.");
  click(await findEnabledButton("Voice input"));
  await findEnabledButton("Send recording");

  const countdown = await screen.findByText(/^0:\d{2} left$/u);
  const tray = countdown.closest<HTMLElement>("[data-composer-voice-tray]");
  if (!tray) {
    throw new Error("Missing voice tray");
  }
  // The countdown takes the clock's place rather than standing beside it.
  expect(within(tray).queryByText(/^\d+:\d{2}$/u)).toBeNull();
});

function mockVoiceUploads(
  uploadedIds: readonly string[],
  unavailable?: () => boolean,
) {
  let uploadIndex = 0;
  context.mocks.api(uploadsContract.preparePrivate, ({ body, respond }) => {
    if (unavailable?.()) {
      return respond(500, {
        error: { code: "INTERNAL_SERVER_ERROR", message: "Upload failed." },
      });
    }
    const id = uploadedIds[uploadIndex]!;
    uploadIndex += 1;
    return respond(200, {
      id,
      filename: "Voice recording.wav",
      url: new URL(
        artifactReferencePath(id, "Voice recording.wav"),
        location.origin,
      ).href,
      contentType: body.contentType,
      size: body.size,
      uploadUrl: `https://storage.example.test/${id}`,
      uploadHeaders: {},
    });
  });
  for (const id of uploadedIds) {
    context.mocks.http.put(`https://storage.example.test/${id}`, () => {
      return new HttpResponse(null, { status: 200 });
    });
  }
  context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
    return respond(200, {
      id: body.id,
      filename: "Voice recording.wav",
      url: new URL(
        artifactReferencePath(body.id, "Voice recording.wav"),
        location.origin,
      ).href,
      contentType: "audio/wav",
      size: 54,
    });
  });
  mockPrivateUrlSequence(
    context,
    Object.fromEntries(
      uploadedIds.map((id) => {
        return [id, [`https://private-files.example/${id}.wav`]];
      }),
    ),
  );
}

test.each(["click", "shortcut"] as const)(
  "voice-only %s sends a single message with the recording and any typed text",
  async (trigger) => {
    const fileId = "b0000000-0000-4000-a000-000000000622";
    const submitted: unknown[] = [];
    createChatCapabilityHelpers(context).installCapabilityChat({
      events: completedConversation("Ready for voice messages."),
      onSend: (body) => {
        submitted.push(body.userMessage);
      },
    });
    context.mocks.browser.voiceInput({ rms: 0.2 });
    mockVoiceUploads([fileId]);
    await setupPage({ context, path: RUN_PATH });
    await screen.findByText("Ready for voice messages.");
    const text = "Please review the recording.";
    if (trigger === "shortcut") {
      await fill(await screen.findByRole("textbox", { name: "Message" }), text);
    }
    click(await findEnabledButton("Voice input"));
    const send = await findEnabledButton("Send recording");
    expect(send.textContent).toBe("");
    if (trigger === "click") {
      click(send);
    } else {
      fireEvent.keyDown(document, {
        key: "E",
        code: "KeyE",
        ctrlKey: true,
        shiftKey: true,
      });
    }
    const voice = { type: "voice", clips: [{ fileId }] };
    await waitFor(() => {
      expect(submitted).toStrictEqual([
        {
          version: 1,
          parts:
            trigger === "click" ? [voice] : [voice, { type: "text", text }],
        },
      ]);
    });
  },
);

test.each(["accepted", "rejected"] as const)(
  "the voice bubble releases the composer before the send receipt (%s)",
  async (outcome) => {
    const receipt = context.mocks.deferred<void>();
    createChatRunFixtures(context).installRunChat({
      chatEvents: completedConversation("Ready for a recording."),
      sendGate: receipt.promise,
    });
    if (outcome === "rejected") {
      context.mocks.api(
        chatEventsContract.send,
        async ({ respond, withSignal }) => {
          await withSignal(receipt.promise);
          return respond(400, {
            error: { code: "BAD_REQUEST", message: "Request rejected" },
          });
        },
      );
    }
    context.mocks.browser.voiceInput({ rms: 0.2 });
    mockVoiceUploads(["b0000000-0000-4000-a000-000000000626"]);
    await setupPage({ context, path: RUN_PATH });
    await screen.findByText("Ready for a recording.");
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, "Listen to this.");
    click(await findEnabledButton("Voice input"));
    click(await findEnabledButton("Send recording"));
    try {
      await screen.findByText("Thinking...");
      await findAction("button", "Play voice message");
      expect(editor).toHaveTextContent(/^$/u);
      expect(queryControl("Voice input")).toBeEnabled();
      await fill(editor, "Next question");
      expect(queryControl("Send")).toBeDisabled();
    } finally {
      receipt.resolve();
    }
    await findEnabledButton(
      outcome === "rejected" ? "Retry sending message" : "Send",
    );
    expect(editor).toHaveTextContent("Next question");
    expect(queryControl("Remove voice draft")).toBeUndefined();
  },
);

test("voice-only recording queues during an active run and ignores the shortcut while sending", async () => {
  const runId = crypto.randomUUID();
  const fileId = "b0000000-0000-4000-a000-000000000624";
  const queued: unknown[] = [];
  createChatRunFixtures(context).installRunChat({
    activeRunIds: [runId],
    chatEvents: [
      promptEvent({ id: runId, runId, seqId: 1, text: "Review the plan" }),
    ],
    onQueuedEventAppend: ({ userMessage }) => {
      queued.push(userMessage);
    },
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  mockVoiceUploads([fileId]);
  const upload = context.mocks.deferred<void>();
  context.mocks.http.put(`https://storage.example.test/${fileId}`, async () => {
    await upload.promise;
    return new HttpResponse(null, { status: 200 });
  });
  await setupPage({ context, path: RUN_PATH });
  await findEnabledButton("Stop");
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Send recording"));
  await screen.findByText("Sending recording…");
  fireEvent.keyDown(document, {
    key: "E",
    code: "KeyE",
    ctrlKey: true,
    shiftKey: true,
  });
  expect(queryAction("button", "Send recording")).toBeNull();
  upload.resolve();
  await waitFor(() => {
    expect(queued).toStrictEqual([
      { version: 1, parts: [{ type: "voice", clips: [{ fileId }] }] },
    ]);
  });
});

test("voice-only recording keeps the send action after an upload failure and retries", async () => {
  const submitted: unknown[] = [];
  createChatCapabilityHelpers(context).installCapabilityChat({
    onSend: (body) => {
      submitted.push(body.userMessage);
    },
    events: completedConversation("Ready to send audio."),
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  const fileId = "b0000000-0000-4000-a000-000000000623";
  let uploadUnavailable = true;
  mockVoiceUploads([fileId], () => {
    return uploadUnavailable;
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Ready to send audio.");
  click(await findEnabledButton("Voice input"));
  const send = await findEnabledButton("Send recording");
  expect(send.textContent).toBe("");
  expect(send).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+Shift+E Control+Shift+E",
  );
  fireEvent.keyDown(document, {
    key: "E",
    code: "KeyE",
    ctrlKey: true,
    shiftKey: true,
  });
  await expect(
    screen.findByText("Your recording is saved."),
  ).resolves.toBeInTheDocument();
  const retry = await findEnabledButton("Send recording");
  expect(retry.textContent).toBe("");
  uploadUnavailable = false;
  click(retry);
  await waitFor(() => {
    expect(submitted).toStrictEqual([
      { version: 1, parts: [{ type: "voice", clips: [{ fileId }] }] },
    ]);
  });
});

test("restores legacy interleaved voice clips into one composer voice slot and removes all clips at once", async () => {
  const firstFileId = "b0000000-0000-4000-a000-000000000612";
  const secondFileId = "b0000000-0000-4000-a000-000000000613";
  const firstClip = {
    type: "voice" as const,
    clips: [{ fileId: firstFileId }],
  };
  const secondClip = {
    type: "voice" as const,
    clips: [{ fileId: secondFileId }],
  };
  const reference = {
    type: "chat_thread" as const,
    threadId: ATTACHMENT_THREAD_ID,
    titleSnapshot: "Project notes",
  };
  const text = { type: "text" as const, text: "Please summarize " };
  const submitted: unknown[] = [];
  mockAttachmentChat(context, {
    draft: {
      draftUserMessage: {
        version: 1,
        parts: [firstClip, text, secondClip, reference],
      },
      draftAttachments: null,
    },
    onSendRequest: (body) => {
      submitted.push(body.userMessage);
    },
  });
  mockPrivateUrlSequence(context, {
    [firstFileId]: ["https://private-files.example/recording-1.wav"],
    [secondFileId]: ["https://private-files.example/recording-2.wav"],
  });
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  const card = editor.closest<HTMLElement>('[data-slot="chat-composer-card"]');
  if (!card) {
    throw new Error("Missing composer card");
  }
  const play = await findNamedButton("Play voice message", card);
  expect(
    queryAllByRoleFast("button", card).filter((button) => {
      return button.getAttribute("aria-label") === "Play voice message";
    }),
  ).toHaveLength(1);
  expect(
    queryAllByRoleFast("button", editor).filter((button) => {
      return button.getAttribute("aria-label") === "Play voice message";
    }),
  ).toHaveLength(0);

  const [, firstMeta, secondMeta] = play.querySelectorAll("audio");
  if (!firstMeta || !secondMeta) {
    throw new Error(
      "Expected metadata elements for both aggregated voice clips",
    );
  }
  Object.defineProperty(firstMeta, "duration", { value: 5 });
  fireEvent.durationChange(firstMeta);
  Object.defineProperty(secondMeta, "duration", { value: 7 });
  fireEvent.durationChange(secondMeta);
  await waitFor(() => {
    expect(play).toHaveTextContent("0:12");
  });

  click(await findNamedButton("Remove voice draft", card));
  await waitFor(() => {
    expect(
      queryAllByRoleFast("button", card).filter((button) => {
        return button.getAttribute("aria-label") === "Play voice message";
      }),
    ).toHaveLength(0);
  });
  expect(editor).toHaveTextContent("Please summarize");
  expect(editor).toHaveTextContent("Project notes");

  click(await findEnabledButton("Send"));
  await waitFor(() => {
    expect(submitted).toStrictEqual([userMessage([text, reference])]);
  });
});
