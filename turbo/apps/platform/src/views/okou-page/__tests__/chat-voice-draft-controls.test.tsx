import {
  act,
  waitFor,
  screen,
  fireEvent,
  cleanup,
  within,
} from "@testing-library/react";
import { voiceIoTranscribeContract } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import { HttpResponse } from "msw";
import { test, expect, vi } from "vitest";
import {
  click,
  setupPage,
  queryAllByRoleFast,
  fill,
} from "../../../__tests__/page-helper.ts";
import {
  testContext,
  createTestRuntime,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import { mockNow, now } from "../../../lib/time.ts";
import {
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
} from "./chat-run-test-fixtures.ts";
import { voiceIoPolishSegmentsContract } from "@okouai/api-contracts/contracts/voice-io-polish";
import {
  createChatCapabilityHelpers,
  RUN_PATH,
  completedConversation,
} from "./chat-capability-test-helpers.ts";
import userEvent from "@testing-library/user-event";
import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import {
  ATTACHMENT_THREAD_ID,
  findNamedButton,
  mockAttachmentChat,
  mockPrivateUrlSequence,
  userMessage,
} from "./chat-attachment-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  billingUsagePackManagementContract,
  billingUsagePackCatalogContract,
  billingStatusContract,
} from "@okouai/api-contracts/contracts/billing";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { voiceIoQuotaContract } from "@okouai/api-contracts/contracts/voice-io-quota";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";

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
  const stop = await findEnabledControl("Transcribe");
  const failed = vi.fn<() => void>();
  context.mocks.browser.failNextIndexedDbAdd(failed);
  click(stop);
  await waitFor(() => {
    expect(failed).toHaveBeenCalledOnce();
    expect(stopped).toHaveBeenCalledWith();
  });
});

test("chat-capability-voice-draft-loading-001 the tray opens with the microphone, the first real PCM buffer enables Transcribe and neither buffer is lost", async () => {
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
  context.mocks.http.post(
    "*" + voiceIoTranscribeContract.segment.path,
    async ({ request }) => {
      const audio = (await request.formData()).get("file");
      if (!(audio instanceof File)) {
        throw new Error("Expected audio file");
      }
      uploaded.resolve(await audio.arrayBuffer());
      return HttpResponse.json({
        transcript: "Audio received",
        language: "en",
      });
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
  await expect(findAction("button", "Transcribe")).resolves.toBeDisabled();
  expect(document.querySelector("[data-voice-level-waveform]")).toBeVisible();
  act(() => {
    return emit(new Float32Array(0));
  });
  await expect(findAction("button", "Transcribe")).resolves.toBeDisabled();
  expect(screen.getByText("Opening microphone...")).toBeInTheDocument();
  act(() => {
    return emit(new Float32Array(4096).fill(0.25));
  });
  const stop = await findEnabledControl("Transcribe");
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

// One incremental segment is fifteen seconds of 16 kHz audio.
const SEGMENT_SAMPLES = 15 * 16_000;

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
  await findEnabledControl("Transcribe");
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

test("Keep recording data after a transcription segment fails", async () => {
  const unavailable =
    "Speech recognition is temporarily unavailable. Your recording is kept.";
  context.mocks.http.post(`*${voiceIoTranscribeContract.segment.path}`, () => {
    return HttpResponse.json(
      { error: { code: "PROVIDER_UNAVAILABLE", message: unavailable } },
      { status: 503 },
    );
  });
  const emit = await startRecording();

  // Record more than one segment before requesting transcription.
  act(() => {
    emit(new Float32Array(SEGMENT_SAMPLES).fill(0.25));
  });
  act(() => {
    emit(new Float32Array(4096).fill(0.25));
  });

  click(await findEnabledControl("Transcribe"));

  await expect(screen.findByText(unavailable)).resolves.toBeInTheDocument();
  await expect(
    findEnabledControl("Remove voice draft"),
  ).resolves.toBeInTheDocument();
  expect(queryControl("Attach audio")).toBeEnabled();
});

test("Discarding a failed transcription lets the next recording start a fresh session", async () => {
  const unavailable =
    "Speech recognition is temporarily unavailable. Your recording is kept.";
  let recovered = false;
  context.mocks.browser.voiceInput({ rms: 0.25 });
  context.mocks.api(voiceIoTranscribeContract.segment, ({ respond }) => {
    if (!recovered) {
      return respond(503, {
        error: { code: "PROVIDER_UNAVAILABLE", message: unavailable },
      });
    }
    return respond(200, { transcript: "New recording.", language: "en" });
  });
  context.mocks.api(voiceIoPolishSegmentsContract.post, ({ body, respond }) => {
    return respond(200, { text: body.segments.join(" ") });
  });
  const editor = await openConversation();
  await record();
  await screen.findByText(unavailable);
  click(await findEnabledControl("Remove voice draft"));
  recovered = true;
  await record();
  await waitFor(() => {
    expect(editor.textContent).toBe("New recording.");
  });
  expect(screen.queryByText(unavailable)).toBeNull();
});

test("Keep genuine transcription failures actionable", async () => {
  const sentry = context.mocks.sentry();
  setupSentryLogger();
  context.mocks.http.post(`*${voiceIoTranscribeContract.segment.path}`, () => {
    return HttpResponse.json(
      {
        error: {
          code: "VOICE_IO_NOT_CONFIGURED",
          message: "Speech recognition is not configured.",
        },
      },
      { status: 502 },
    );
  });
  await startRecording();

  click(await findEnabledControl("Transcribe"));

  await expect(
    screen.findByText("Speech recognition is not configured."),
  ).resolves.toBeInTheDocument();
  await expect(
    findEnabledControl("Remove voice draft"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(sentry.reports).toContainEqual(
      expect.objectContaining({
        type: "exception",
        error: expect.objectContaining({
          code: "VOICE_IO_NOT_CONFIGURED",
          status: 502,
        }),
      }),
    );
  });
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
  await expect(findEnabledControl("Transcribe")).resolves.toBeInTheDocument();
});

test("chat-capability-voice-polish-001 polishes the earlier speech without the recording's silent final second", async () => {
  const sampleRate = 16_000;
  context.mocks.browser.voiceInput({
    rms: 0.18,
    onPcmCapture(emit) {
      emit(new Float32Array(15 * sampleRate).fill(0.18));
    },
    finalPcmSamples: new Float32Array(sampleRate),
    vadProbability: 0.9,
  });
  context.mocks.http.post(
    "*" + voiceIoTranscribeContract.segment.path,
    async ({ request }) => {
      const audio = (await request.formData()).get("file") as File;
      const pcm = new Int16Array(await audio.arrayBuffer(), 44);
      const transcript =
        pcm.at(-1) === 0 ? "Spurious tail." : "Earlier speech.";
      return HttpResponse.json({ transcript, language: "en" });
    },
  );
  context.mocks.api(voiceIoPolishSegmentsContract.post, ({ body, respond }) => {
    return respond(200, { text: body.segments.join(" ") });
  });
  createChatCapabilityHelpers(context).installCapabilityChat({ events: [] });
  await setupPage({ context, path: RUN_PATH });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Transcribe"));
  await waitFor(() => {
    expect(editor.textContent).toBe("Earlier speech.");
  });
});

async function openConversation() {
  const reply = "The launch update is scheduled for the team.";
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("The launch plan has been approved.", reply),
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText(reply);
  return await screen.findByRole("textbox", { name: "Message" });
}
async function record() {
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Transcribe"));
}
function positionCaret(editor: HTMLElement, offset: number) {
  editor.focus();
  const node = editor.querySelector("p")!.firstChild!;
  window.getSelection()!.collapse(node, offset);
  fireEvent(document, new Event("selectionchange"));
  fireEvent.mouseUp(editor);
}
test("chat-capability-voice-input-003 inserts the polished launch update at the chosen caret and accepts more typing there", async () => {
  const response = context.mocks.deferred<void>();
  context.mocks.browser.voiceInput({ rms: 0.12 });
  context.mocks.http.post(
    "*" + voiceIoTranscribeContract.segment.path,
    async () => {
      await response.promise;
      return HttpResponse.json({
        transcript: "send launch update tomorrow",
        language: "en",
      });
    },
  );
  context.mocks.api(voiceIoPolishSegmentsContract.post, ({ respond }) => {
    return respond(200, { text: "Send the launch update tomorrow." });
  });
  const editor = await openConversation();
  await fill(editor, "Opening  closing");
  positionCaret(editor, 8);
  click(await findEnabledButton("Voice input"));
  const stop = await findEnabledButton("Transcribe");
  positionCaret(editor, editor.textContent!.length);
  click(stop);
  await screen.findByText("Transcribing");
  positionCaret(editor, 8);
  response.resolve();
  await waitFor(() => {
    expect(editor.textContent?.replace(/\s+/gu, " ")).toBe(
      "Opening Send the launch update tomorrow. closing",
    );
  });
  expect(editor).toHaveFocus();
  expect(window.getSelection()?.isCollapsed).toBeTruthy();
  await userEvent.keyboard(" Additional note.");
  expect(editor.textContent?.replace(/\s+/gu, " ")).toBe(
    "Opening Send the launch update tomorrow. Additional note. closing",
  );
});
test("chat-capability-voice-input-004 returns an empty composer after silent audio", async () => {
  context.mocks.browser.voiceInput({
    rms: 0,
    vadProbability: 0,
    onPcmCapture(emit) {
      emit(new Float32Array(16_000));
    },
    finalPcmSamples: new Float32Array(0),
  });
  const editor = await openConversation();
  await record();
  await screen.findByText("No speech detected. Please record again.");
  await expect(findEnabledButton("Voice input")).resolves.toBeEnabled();
  expect(editor.textContent).toBe("");
});
test("chat-capability-voice-input-006 preserves the selected draft on a no-content transcription and accepts replacement text", async () => {
  context.mocks.browser.voiceInput({ rms: 0.12 });
  const noContent = context.mocks.deferred<void>();
  context.mocks.http.post(
    "*" + voiceIoTranscribeContract.segment.path,
    async () => {
      await noContent.promise;
      return new HttpResponse(null, { status: 204 });
    },
  );
  const editor = await openConversation();
  const saved = "Keep the existing draft";
  await fill(editor, saved);
  await userEvent.keyboard("{Control>}a{/Control}");
  await record();
  await screen.findByText("Transcribing");
  noContent.resolve();
  await expect(findEnabledButton("Voice input")).resolves.toBeEnabled();
  expect(editor.textContent).toBe(saved);
  expect(window.getSelection()?.toString()).toBe(saved);
  await expect(findEnabledButton("Add")).resolves.toBeVisible();
  await expect(findEnabledButton("Send")).resolves.toBeEnabled();
  await userEvent.keyboard("New words.");
  expect(editor.textContent).toBe("New words.");
});

test.each(["acknowledged", "lost", "rejected"] as const)(
  "voice-draft-opus-001 attaches the full recording after a %s first PATCH response",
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
    await setupPage({ context, path: RUN_PATH });
    await screen.findByText("Ready for Opus.");
    click(await findEnabledButton("Voice input"));
    const attach = await findEnabledButton("Attach audio");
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
    click(attach);
    if (outcome === "rejected") {
      await screen.findByText("Your recording is saved.");
      click(await findEnabledButton("Attach audio"));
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
  const dictationRequests: string[] = [];
  context.mocks.http.post(
    "*/api/voice-io/transcribe/segment",
    ({ request }) => {
      dictationRequests.push(request.url);
      return HttpResponse.json({
        transcript: "Unexpected dictation",
        language: "en",
      });
    },
  );
  context.mocks.http.post("*/api/voice-io/polish/segments", ({ request }) => {
    dictationRequests.push(request.url);
    return HttpResponse.json({ text: "Unexpected dictation" });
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
  const voiceButton = await findEnabledButton("Attach audio");
  const textButton = await findEnabledButton("Transcribe");
  expect(voiceButton).not.toHaveAttribute("aria-keyshortcuts");
  expect(textButton).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+Shift+E Control+Shift+E",
  );
  click(voiceButton);
  const editor = await screen.findByRole("textbox", { name: "Message" });
  const card = editor.closest<HTMLElement>('[data-slot="chat-composer-card"]');
  if (!card) {
    throw new Error("Missing composer card");
  }
  const play = await findNamedButton("Play voice message", card);
  expect(
    queryAllByRoleFast("button", editor).filter((button) => {
      return button.getAttribute("aria-label") === "Play voice message";
    }),
  ).toHaveLength(0);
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
  const [audio, metadata] = play.querySelectorAll("audio");
  if (!audio || !metadata) {
    throw new Error("Missing recording media");
  }
  vi.spyOn(audio, "play").mockResolvedValue();
  vi.spyOn(audio, "pause").mockImplementation(() => {});
  Object.defineProperty(metadata, "duration", { value: 12 });
  fireEvent.durationChange(metadata);
  await waitFor(() => {
    expect(play).toHaveTextContent("0:12");
  });
  click(play);
  click(await findNamedButton("Pause voice message", card));
  await findNamedButton("Play voice message", card);
  expect(submitted).toHaveLength(0);
  click(await findEnabledButton("Send"));
  await waitFor(() => {
    expect(submitted).toStrictEqual([
      { version: 1, parts: [{ type: "voice", clips: [{ fileId }] }] },
    ]);
  });
  expect(dictationRequests).toHaveLength(0);
});

test("voice-draft-audio-016 Transcribe and the shortcut transcribe to text while Attach audio uploads with one status in the tray", async () => {
  const uploadReady = context.mocks.deferred<void>();
  const uploadRequests: string[] = [];
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Ready for dual voice actions."),
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  context.mocks.http.post("*" + voiceIoTranscribeContract.segment.path, () => {
    return HttpResponse.json({
      transcript: "transcribe via shortcut",
      language: "en",
    });
  });
  context.mocks.api(voiceIoPolishSegmentsContract.post, ({ respond }) => {
    return respond(200, { text: "Transcribe via shortcut." });
  });
  context.mocks.api(uploadsContract.preparePrivate, ({ body, respond }) => {
    uploadRequests.push(body.contentType);
    return respond(200, {
      id: "b0000000-0000-4000-a000-000000000619",
      filename: "Voice recording.wav",
      url: new URL(
        artifactReferencePath(
          "b0000000-0000-4000-a000-000000000619",
          "Voice recording.wav",
        ),
        location.origin,
      ).href,
      contentType: body.contentType,
      size: body.size,
      uploadUrl: "https://storage.example.test/private-voice-016",
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(
    "https://storage.example.test/private-voice-016",
    async () => {
      await uploadReady.promise;
      return new HttpResponse(null, { status: 200 });
    },
  );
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
  mockPrivateUrlSequence(context, {
    "b0000000-0000-4000-a000-000000000619": [
      "https://private-files.example/recording-016.wav",
    ],
  });

  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Ready for dual voice actions.");
  const editor = await screen.findByRole("textbox", { name: "Message" });

  // Default shortcut finishes recording as Text, not Voice.
  click(await findEnabledButton("Voice input"));
  await findEnabledButton("Transcribe");
  fireEvent.keyDown(document, {
    key: "E",
    code: "KeyE",
    ctrlKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    expect(editor.textContent).toBe("Transcribe via shortcut.");
  });
  expect(uploadRequests).toHaveLength(0);

  // Attach audio uploads and inserts into the composer; the tray reports the
  // upload in place of its actions.
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Attach audio"));
  const uploadingLabel = await screen.findByText("Uploading recording…");
  const tray = uploadingLabel.closest<HTMLElement>(
    "[data-composer-voice-tray]",
  );
  if (!tray) {
    throw new Error("Missing voice tray");
  }
  expect(within(tray).getByRole("status")).toHaveTextContent(
    /^Uploading recording…$/u,
  );
  // The actions step aside for the status, out of reach until it finishes.
  expect(queryAction("button", "Transcribe", tray)).toBeNull();
  expect(queryAction("button", "Attach audio", tray)).toBeNull();
  uploadReady.resolve();
  const card = editor.closest<HTMLElement>('[data-slot="chat-composer-card"]');
  if (!card) {
    throw new Error("Missing composer card");
  }
  await findNamedButton("Play voice message", card);
  expect(
    queryAllByRoleFast("button", editor).filter((button) => {
      return button.getAttribute("aria-label") === "Play voice message";
    }),
  ).toHaveLength(0);
  expect(uploadRequests).toHaveLength(1);
});

test("A voice message counts down its last minute in place of the clock", async () => {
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
  await findEnabledButton("Transcribe");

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
    await setupPage({
      context,
      path: RUN_PATH,
      featureSwitches: { [FeatureSwitchKey.ComposerVoiceOnly]: true },
    });
    await screen.findByText("Ready for voice messages.");
    const text = "Please review the recording.";
    if (trigger === "shortcut") {
      await fill(await screen.findByRole("textbox", { name: "Message" }), text);
    }
    click(await findEnabledButton("Voice input"));
    const send = await findEnabledButton("Send recording");
    expect(send.textContent).toBe("");
    expect(queryAction("button", "Attach audio")).toBeNull();
    expect(queryAction("button", "Transcribe")).toBeNull();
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
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.ComposerVoiceOnly]: true },
  });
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

test("voice-only recording keeps the send action after an upload failure and retries without dictation", async () => {
  const submitted: unknown[] = [];
  createChatCapabilityHelpers(context).installCapabilityChat({
    onSend: (body) => {
      submitted.push(body.userMessage);
    },
    events: completedConversation("Ready to send audio."),
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  // Leave transcription unhandled so sending audio to it fails the test.
  const fileId = "b0000000-0000-4000-a000-000000000623";
  let uploadUnavailable = true;
  mockVoiceUploads([fileId], () => {
    return uploadUnavailable;
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.ComposerVoiceOnly]: true },
  });
  await screen.findByText("Ready to send audio.");
  click(await findEnabledButton("Voice input"));
  const send = await findEnabledButton("Send recording");
  expect(send.textContent).toBe("");
  expect(send).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+Shift+E Control+Shift+E",
  );
  expect(queryAction("button", "Transcribe")).toBeNull();
  fireEvent.keyDown(document, {
    key: "E",
    code: "KeyE",
    ctrlKey: true,
    shiftKey: true,
  });
  await expect(
    screen.findByText("Your recording is saved."),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Transcribe")).toBeNull();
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

test("voice-draft-audio-017 keeps Transcribe enabled on the recovery tray after an Attach audio upload failure", async () => {
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Ready for upload recovery."),
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  context.mocks.api(uploadsContract.preparePrivate, ({ body, respond }) => {
    return respond(200, {
      id: "b0000000-0000-4000-a000-000000000620",
      filename: "Voice recording.wav",
      url: new URL(
        artifactReferencePath(
          "b0000000-0000-4000-a000-000000000620",
          "Voice recording.wav",
        ),
        location.origin,
      ).href,
      contentType: body.contentType,
      size: body.size,
      uploadUrl: "https://storage.example.test/private-voice-017",
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(
    "https://storage.example.test/private-voice-017",
    () => {
      return new HttpResponse(null, { status: 500 });
    },
  );
  context.mocks.http.post("*" + voiceIoTranscribeContract.segment.path, () => {
    return HttpResponse.json({
      transcript: "recovered as text",
      language: "en",
    });
  });
  context.mocks.api(voiceIoPolishSegmentsContract.post, ({ respond }) => {
    return respond(200, { text: "Recovered as text." });
  });

  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Ready for upload recovery.");
  const editor = await screen.findByRole("textbox", { name: "Message" });

  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Attach audio"));

  await expect(
    screen.findByText("Your recording is saved."),
  ).resolves.toBeInTheDocument();
  const textButton = await findEnabledButton("Transcribe");
  click(textButton);

  await waitFor(() => {
    expect(editor.textContent).toBe("Recovered as text.");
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

test("aggregates consecutive recordings into one voice slot and submits them in recording order", async () => {
  const firstFileId = "b0000000-0000-4000-a000-000000000631";
  const secondFileId = "b0000000-0000-4000-a000-000000000632";
  const submitted: unknown[] = [];

  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Ready for multi-clip voice."),
    onSend: (send) => {
      submitted.push(send.userMessage);
    },
  });
  context.mocks.browser.voiceInput({ rms: 0.2 });
  mockVoiceUploads([firstFileId, secondFileId]);

  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Ready for multi-clip voice.");
  const editor = await screen.findByRole("textbox", { name: "Message" });
  const card = editor.closest<HTMLElement>('[data-slot="chat-composer-card"]');
  if (!card) {
    throw new Error("Missing composer card");
  }

  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Attach audio"));
  await findNamedButton("Play voice message", card);

  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Attach audio"));
  await waitFor(() => {
    const play = queryAllByRoleFast("button", card).filter((button) => {
      return button.getAttribute("aria-label") === "Play voice message";
    });
    expect(play).toHaveLength(1);
    expect(play[0]?.querySelectorAll("audio")).toHaveLength(3);
  });

  click(await findEnabledButton("Send"));
  await waitFor(() => {
    expect(submitted).toStrictEqual([
      {
        version: 1,
        parts: [
          {
            type: "voice",
            clips: [{ fileId: firstFileId }, { fileId: secondFileId }],
          },
        ],
      },
    ]);
  });
});

async function visitAs(id: string) {
  const app = createTestRuntime(context);
  await setupPage({
    context: app,
    path: "/",
    auth: { user: { id, fullName: id } },
  });
  return app;
}

test.each(["delivered", "withheld"] as const)(
  "chat-capability-voice-isolation-001 the next member starts with a clean composer while the previous voice model is %s",
  async (response) => {
    const started = context.mocks.deferred<void>();
    const model = context.mocks.deferred<void>();
    const released = context.mocks.deferred<void>();
    context.mocks.browser.voiceInput({
      rms: 0.25,
      vadModelReady() {
        started.resolve();
        return model.promise;
      },
      onVadRelease() {
        released.resolve();
      },
    });
    const original = await visitAs("first-dictating-member");
    click(await findEnabledButton("Voice input"));
    click(await findEnabledButton("Transcribe"));
    await waitFor(() => {
      expect(started.settled()).toBeTruthy();
    });
    cleanup();
    original.dispose();
    try {
      await visitAs("next-dictating-member");
      const editor = await findComposerEditor();
      if (response === "delivered") {
        model.resolve();
      }
      await waitFor(() => {
        expect(released.settled()).toBe(response === "delivered");
      });
      expect(editor.textContent).toBe("");
      expect(queryFastControl("button", "Transcribe")).toBeNull();
    } finally {
      if (!model.settled()) {
        model.resolve();
      }
    }
  },
);

test("chat-capability-voice-isolation-002 a new member can start dictation after the previous member's recording failed", async () => {
  context.mocks.browser.voiceInput({ rms: 0.25 });
  context.mocks.http.post("*" + voiceIoTranscribeContract.segment.path, () => {
    return HttpResponse.json(
      { error: { code: "FAILED", message: "Cannot transcribe the recording" } },
      { status: 503 },
    );
  });
  const original = await visitAs("previous-recording-owner");
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Transcribe"));
  await findFastControl("button", "Transcribe");
  cleanup();
  original.dispose();
  await visitAs("new-recording-owner");
  await expect(findEnabledButton("Voice input")).resolves.toBeEnabled();
  expect(queryFastControl("button", "Transcribe")).toBeNull();
});

async function startMeteredVoiceInput(
  tier: "limited-free-1" | "pro",
  role: "admin" | "member",
  usage: { count: number },
) {
  context.mocks.browser.voiceInput({ rms: 0.12 });
  createChatCapabilityHelpers(context).installCapabilityChat({ events: [] });
  context.mocks.api(orgContract.get, ({ respond }) => {
    return respond(200, {
      id: "org_default",
      name: "Launch team",
      role,
      tier,
      computerLimit: tier === "pro" ? 5 : 1,
    });
  });
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      ...billingPlanCapabilities(tier),
      onboardingPaymentPending: false,
      hasSubscription: tier === "pro",
      subscriptionStatus: tier === "pro" ? "active" : null,
      tier,
    });
  });
  context.mocks.api(voiceIoQuotaContract.get, ({ respond }) => {
    return respond(200, {
      count: usage.count,
      limit: 10,
      allowed: usage.count < 10,
    });
  });
  context.mocks.api(billingUsagePackCatalogContract.get, ({ respond }) => {
    return respond(200, {
      teamBasePriceUsd: 160,
      usagePacks: [
        {
          usagePackUsd: 20,
          priceUsd: 20,
          purchasedCredits: 2000,
          bonusCredits: 200,
          totalCredits: 2200,
        },
      ],
    });
  });
  context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "No managed plan" },
    });
  });
  await setupPage({ context, path: RUN_PATH });
  click(await findEnabledButton("Voice input"));
}

test("chat-capability-voice-quota-001 offers Pro and Team to the free workspace admin at the voice limit", async () => {
  const telemetry = context.mocks.posthog();
  await startMeteredVoiceInput("limited-free-1", "admin", { count: 10 });
  click(await findEnabledButton("Transcribe"));
  await screen.findByText(
    "Voice input limit reached. Upgrade to Pro or Team for higher limits.",
  );
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  await expect(
    within(chooser).findByRole("article", { name: "Pro plan" }),
  ).resolves.toBeVisible();
  await expect(
    within(chooser).findByRole("article", { name: "Team plan" }),
  ).resolves.toBeVisible();
  expect(
    telemetry.events.find((event) => {
      return event.name === "billing_upgrade_dialog_opened";
    })?.properties,
  ).toMatchObject({ entry_point: "voice_quota" });
});

test("chat-capability-voice-quota-002 offers Team after the Pro admin's transcription reaches the limit", async () => {
  const usage = { count: 9 };
  context.mocks.http.post("*" + voiceIoTranscribeContract.segment.path, () => {
    usage.count = 10;
    return HttpResponse.json(
      {
        error: {
          code: "DAILY_RATE_LIMIT_EXCEEDED",
          message: "Voice limit reached",
        },
        quota: { count: 10, limit: 10 },
      },
      { status: 429 },
    );
  });
  await startMeteredVoiceInput("pro", "admin", usage);
  click(await findEnabledButton("Transcribe"));
  await screen.findByText(
    "Voice input limit reached. Upgrade to Team for higher limits.",
  );
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  await expect(
    within(chooser).findByRole("article", { name: "Team plan" }),
  ).resolves.toBeVisible();
});

test("chat-capability-voice-quota-004 directs a free workspace member to an admin from the current chat", async () => {
  await startMeteredVoiceInput("limited-free-1", "member", { count: 10 });
  click(await findEnabledButton("Transcribe"));
  await screen.findByText(
    "Voice input limit reached. Ask a workspace admin to upgrade for higher limits.",
  );
  expect(screen.queryByRole("dialog")).toBeNull();
});

const mainChat = "Launch notes";
const sideChat = "Voice review";
const nextChat = "New agenda";
const nextThread = chatListThread(63, nextChat);

function findVoiceChat(title: string) {
  return waitFor(() => {
    const chat = screen
      .queryAllByRole("region", { name: "Chat thread" })
      .find((region) => {
        return within(region).queryByText(title) !== null;
      });
    if (!chat) {
      throw new Error("Missing chat for " + title);
    }
    return chat;
  });
}

function mockPendingVoiceLimit() {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.browser.voiceInput({ rms: 0.12 });
  context.mocks.api(voiceIoQuotaContract.get, ({ respond }) => {
    const exhausted = release.settled();
    return respond(200, {
      count: exhausted ? 10 : 9,
      limit: 10,
      allowed: !exhausted,
    });
  });
  context.mocks.api(voiceIoTranscribeContract.segment, async ({ respond }) => {
    if (!started.settled()) {
      started.resolve();
    }
    await release.promise;
    return respond(429, {
      error: {
        code: "DAILY_RATE_LIMIT_EXCEEDED",
        message: "Voice limit reached",
      },
      quota: { count: 10, limit: 10 },
    });
  });
  return { started: started.promise, respond: release.resolve };
}

async function transcribeInSplitChat(title: string) {
  const main = chatListThread(61, mainChat);
  const side = chatListThread(62, sideChat);
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 946,
    threads: [main, side, nextThread],
  });
  const limit = mockPendingVoiceLimit();
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    ...pageOptions,
    path: "/chats/" + main.id + "?pnl_type=chat&pnl_threadId=" + side.id,
    featureSwitches: { [FeatureSwitchKey.KeepPanelOnNavigation]: true },
  });
  const chat = await findVoiceChat(title);
  click(await findEnabledButton("Voice input", chat));
  click(await findEnabledButton("Transcribe", chat));
  await within(chat).findByText("Transcribing");
  await limit.started;
  return limit;
}

test.each([nextChat, "Workflows"])(
  "Back dismisses the side chat's voice upgrade after navigating to %s",
  async (destination) => {
    const limit = await transcribeInSplitChat(sideChat);
    click(await findFastControl("link", destination));
    if (destination === nextChat) {
      await findEnabledButton("Voice input", await findVoiceChat(nextChat));
    } else {
      await screen.findByRole("heading", { name: "Workflows" });
    }
    expect(location.pathname).toBe(
      destination === nextChat ? "/chats/" + nextThread.id : "/workflows",
    );
    expect(
      within(await findVoiceChat(sideChat)).getByText("Transcribing"),
    ).toBeVisible();
    const destinationUrl = location.href;
    limit.respond();
    const chooser = await screen.findByRole("dialog", {
      name: "Choose a plan",
    });
    await expect(
      within(chooser).findByRole("article", { name: "Team plan" }),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      const params = new URLSearchParams(location.search);
      expect(params.get("settings")).toBe("billing");
      expect(params.get("billingView")).toBe("plans");
    });

    window.history.back();
    await waitFor(() => {
      expect(location.href).toBe(destinationUrl);
      expect(screen.queryByRole("dialog")).toBeNull();
    });
    await expect(
      findEnabledButton("Transcribe", await findVoiceChat(sideChat)),
    ).resolves.toBeEnabled();
  },
);

async function expectUninterruptedDraft(container: HTMLElement) {
  const editor = await within(container).findByRole("textbox", {
    name: "Message",
  });
  await fill(editor, "Keep working here");
  expect(editor).toHaveTextContent("Keep working here");
  await expect(findEnabledButton("Send", container)).resolves.toBeEnabled();
  expect(screen.queryByText(/Voice input limit reached/)).toBeNull();
  expect(screen.queryByRole("dialog", { name: "Choose a plan" })).toBeNull();
  expect(new URLSearchParams(location.search).has("settings")).toBeFalsy();
}

test("a late voice limit from the previous main chat does not interrupt the new chat", async () => {
  const limit = await transcribeInSplitChat(mainChat);
  click(await findFastControl("link", nextChat));
  const chat = await findVoiceChat(nextChat);
  await expect(findEnabledButton("Voice input", chat)).resolves.toBeEnabled();
  limit.respond();
  await expectUninterruptedDraft(chat);
});

test("closing the side chat prevents its late voice limit from interrupting the main chat", async () => {
  const limit = await transcribeInSplitChat(sideChat);
  click(
    await findFastControl("button", "Close", await findVoiceChat(sideChat)),
  );
  const remaining = await screen.findByRole("region", { name: "Chat thread" });
  expect(within(remaining).getByText(mainChat)).toBeInTheDocument();
  limit.respond();
  await expectUninterruptedDraft(remaining);
});

test("a voice limit returned after the app unmounts does not prompt the next member to upgrade", async () => {
  const limit = mockPendingVoiceLimit();
  const original = await visitAs("previous-voice-admin");
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Transcribe"));
  await screen.findByText("Transcribing");
  await limit.started;
  cleanup();
  original.dispose();
  await visitAs("next-voice-admin");
  await expect(findEnabledButton("Voice input")).resolves.toBeEnabled();
  limit.respond();
  await expectUninterruptedDraft(document.body);
});
