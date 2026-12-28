import { findNamedMenuItem } from "./chat-attachment-test-helpers.ts";
import { test, expect } from "vitest";
import { HttpResponse } from "msw";
import {
  act,
  screen,
  waitFor,
  within,
  fireEvent,
} from "@testing-library/react";
import { click, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import {
  attachment,
  assistantRow,
  userRow,
  fileParts,
  conversation,
  serveUploaded,
} from "./attachment-preview-boundaries.ts";
const context = testContext();
test("chat-attachment-message-previews-001 only the complete public video address opens a rich preview", async () => {
  const short = "cdn.okou.io/artifacts/expedition/run/partial.mp4",
    relative = "/artifacts/expedition/run/relative.mp4",
    url = "https://cdn.okou.io/artifacts/expedition/run/route.mp4";
  await conversation(context, {
    chatEvents: [
      assistantRow([short, relative, "![route.mp4](" + url + ")"].join("\n\n")),
    ],
  });
  const open = await findAction("button", "Preview route.mp4");
  await waitFor(() => {
    return expect(open).toBeVisible();
  });
  const message = open.closest('[data-role="assistant"]')!;
  expect(message).toHaveTextContent(short);
  expect(message).toHaveTextContent(relative);
  expect(
    Array.from(
      message.querySelectorAll('button[aria-label^="Preview "]'),
      (b) => {
        return b.getAttribute("aria-label");
      },
    ),
  ).toStrictEqual(["Preview route.mp4"]);
});
test.each([
  [
    "chat-attachment-message-previews-007",
    "demo.mp4",
    "video/mp4",
    "Preview demo.mp4",
    "video",
  ],
  [
    "chat-attachment-message-previews-008",
    "brief.pdf",
    "application/pdf",
    "Open pdf preview for brief.pdf",
    "iframe",
  ],
] as const)(
  "%s closes a persisted file after opening its split preview",
  async (_id, name, mime, action, tag) => {
    const file = attachment(name, mime);
    serveUploaded(context, [file]);
    await conversation(context, { chatEvents: [userRow(fileParts([file]))] });
    click(await findAction("button", action));
    const side = await screen.findByTestId("artifact-sidebar");
    await waitFor(() => {
      return expect(side.querySelector(tag)?.getAttribute("src")).toContain(
        file.url,
      );
    });
    click(await findAction("button", "Close artifact", side));
    await waitFor(() => {
      return expect(side).not.toBeInTheDocument();
    });
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  },
);
test("chat-attachment-message-previews-010 fullscreen keeps the quarterly deck and downloads its HTML", async () => {
  const file = attachment("quarterly-deck.html", "text/html");
  serveUploaded(context, [file]);
  const browser = context.mocks.browser.blobDownload();
  context.mocks.http.get(file.url.split("?")[0], () => {
    return HttpResponse.html("<h1>Quarterly plan</h1>");
  });
  await conversation(context, { chatEvents: [userRow(fileParts([file]))] });
  click(
    await findAction("button", "Open html preview for quarterly-deck.html"),
  );
  const dialog = await screen.findByTestId("artifact-sidebar");
  for (const control of ["Enter fullscreen", "Exit fullscreen"]) {
    click(await findAction("button", control, dialog));
    await waitFor(() => {
      return expect(dialog.querySelector("iframe")?.src).toContain(file.url);
    });
  }
  await expect(
    findAction("button", "Enter fullscreen", dialog),
  ).resolves.toBeEnabled();
  click(await findAction("button", "Download artifact", dialog));
  click(await findNamedMenuItem("Download"));

  await waitFor(() => {
    return expect(
      browser.downloads.map((d) => {
        return d.filename;
      }),
    ).toStrictEqual([file.filename]);
  });
});
test("chat-attachment-message-previews-012 a Slack message keeps its permalink while opening the Markdown attachment", async () => {
  const doc = attachment("handoff.md", "text/markdown");
  const href = "https://work.slack.com/archives/C043/p1720000011111111";
  serveUploaded(context, [doc]);
  context.mocks.http.get(doc.url.split("?")[0], () => {
    return HttpResponse.text("# North ridge checklist");
  });
  await conversation(context, {
    chatEvents: [
      userRow([
        { type: "source", kind: "slack", href },
        ...fileParts([doc]),
        { type: "text", text: "Review the trail notes." },
      ]),
    ],
  });
  const row = (await screen.findByText("Review the trail notes.")).closest(
    '[data-role="user"]',
  )!;
  const link = row.querySelector('a[href="' + href + '"]');
  expect(link).toBeVisible();
  click(
    await findAction("button", "Open markdown preview for handoff.md", row),
  );
  const dialog = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(dialog).findByRole("heading", {
      name: "North ridge checklist",
    }),
  ).resolves.toBeVisible();
  expect(link).toHaveAttribute("href", href);
  expect(row).toHaveTextContent("Review the trail notes.");
});
test("chat-attachment-message-previews-013 a Lark binary JPEG opens its signed original from a thumbnail", async () => {
  const file = attachment("field-photo", "image/jpeg");
  file.url =
    "https://media.r2.cloudflarestorage.com/bucket/asset?X-Amz-Signature=sample";
  serveUploaded(context, [file]);
  await conversation(context, {
    chatEvents: [
      userRow([
        {
          type: "source",
          kind: "lark",
          href: "https://applink.larksuite.com/client/chat/open?openId=sample",
        },
        ...fileParts([file]),
      ]),
    ],
  });
  const img = (await screen.findByAltText(file.filename)) as HTMLImageElement;
  await waitFor(() => {
    return expect(img.src).toContain("/cdn-cgi/image/width=160,height=144,");
  });
  expect(img.src).toContain(file.url);
  fireEvent.load(img);
  click(await findAction("link", "Preview " + file.filename));
  const dialog = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    return expect(dialog.querySelector("img")).toHaveAttribute("src", file.url);
  });
});
test("chat-attachment-message-previews-014 media precedes file chips and the message text", async () => {
  const files = [
    attachment("scene.png", "image/png"),
    attachment("tour.mp4", "video/mp4"),
    attachment("plan.pdf", "application/pdf"),
    attachment("log.txt", "text/plain"),
  ];
  const recording = attachment("trail-summary.wav", "audio/wav");
  serveUploaded(context, [...files, recording]);
  await conversation(context, {
    chatEvents: [
      userRow([
        { type: "voice", clips: [{ fileId: recording.id }] },
        ...fileParts([files[2], files[0], files[3], files[1]]),
        { type: "text", text: "Read after the attachments." },
      ]),
    ],
  });
  const ordered = [
    await findAction("link", "Preview scene.png"),
    await findAction("button", "Preview tour.mp4"),
    await findAction("button", "Open pdf preview for plan.pdf"),
    await findAction("button", "Open text preview for log.txt"),
    await findAction("button", "Play voice message"),
    await screen.findByText("Read after the attachments."),
  ];
  for (const [index, node] of ordered.slice(1).entries()) {
    expect(
      ordered[index].compareDocumentPosition(node) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
  }
});
test("chat-attachment-message-previews-015 typed image syntax remains an ordered text link", async () => {
  const url = "https://cdn.okou.io/artifacts/field/run/slope.png";
  const text = "Before ![Slope](" + url + ") after";
  await conversation(context, {
    chatEvents: [userRow([{ type: "text", text }])],
  });
  const link = await findAction("link", url);
  const row = link.closest('[data-role="user"]');
  expect(row).toHaveTextContent(text);
  expect(link).toHaveAttribute("href", url);
  expect(
    row?.querySelector("img,video,[data-testid=attachment-preview-file]"),
  ).toBeNull();
  expect(queryAction("link", "Preview slope.png", row!)).toBeNull();
});

test("A forwarded voice-only message shows its source link and a standalone player", async () => {
  const recording = attachment("trail-report.wav", "audio/wav");
  const sourceThreadId = crypto.randomUUID();
  const sourceRunId = crypto.randomUUID();
  serveUploaded(context, [recording]);
  await conversation(context, {
    chatEvents: [
      userRow([
        { type: "voice", clips: [{ fileId: recording.id }] },
        {
          type: "chat_thread",
          threadId: sourceThreadId,
          runId: sourceRunId,
          titleSnapshot: "Trail survey",
        },
      ]),
    ],
  });

  const source = await findAction("link", "Trail survey");
  expect(source).toHaveAttribute(
    "href",
    `/chats/${sourceThreadId}#run-${sourceRunId}`,
  );
  const row = source.closest<HTMLElement>('[data-role="user"]')!;
  const play = await findAction("button", "Play voice message", row);
  expect(row.querySelector('[data-slot="chat-user-message"]')).toBeNull();
  expect(
    play.closest('[data-slot="chat-user-message-attachments"]'),
  ).toBeNull();
});

test("A voice-only message offers no Copy, while a voice message with text keeps it", async () => {
  const recordings = [
    attachment("standup.wav", "audio/wav"),
    attachment("retro.wav", "audio/wav"),
  ];
  serveUploaded(context, recordings);
  await conversation(context, {
    chatEvents: [
      // Every sent message also records the model it ran with.
      userRow([
        { type: "voice", clips: [{ fileId: recordings[0]!.id }] },
        { type: "model", selectedModel: "gpt-6-luna" },
      ]),
      userRow([
        { type: "text", text: "Notes from the retro" },
        { type: "voice", clips: [{ fileId: recordings[1]!.id }] },
        { type: "model", selectedModel: "gpt-6-luna" },
      ]),
    ],
  });

  await screen.findByText("Notes from the retro");
  const [voiceOnly, withText] = Array.from(
    document.querySelectorAll<HTMLElement>('[data-role="user"]'),
  );
  if (!voiceOnly || !withText) {
    throw new Error("Expected two user messages");
  }
  await findAction("button", "Play voice message", voiceOnly);
  // The row keeps its height for the burst spacing; only the button is gone.
  expect(
    voiceOnly.querySelector("[data-chat-user-message-actions]"),
  ).not.toBeNull();
  expect(queryAction("button", "Copy message", voiceOnly)).toBeNull();
  await expect(
    findAction("button", "Copy message", withText),
  ).resolves.toBeInTheDocument();
});

async function playVoiceClip(player: HTMLElement, url: string) {
  const audio = player.querySelector<HTMLAudioElement>(
    "audio:not([preload=metadata])",
  );
  if (!audio) {
    throw new Error("Voice note has no playback element");
  }
  click(player);
  await waitFor(() => {
    expect(audio.src).toBe(url);
    expect(audio.paused).toBeFalsy();
  });
  return audio;
}

test("A voice note uses recorded time for its total and clip boundaries even when media timing is inaccurate", async () => {
  const first = {
    ...attachment("voice.ogg", "audio/ogg"),
    voiceDurationSeconds: 308.544,
  };
  const second = {
    ...attachment("follow-up.ogg", "audio/ogg"),
    voiceDurationSeconds: 2.5,
  };
  serveUploaded(context, [first, second]);
  await conversation(context, {
    chatEvents: [
      userRow([
        { type: "voice", clips: [{ fileId: first.id }, { fileId: second.id }] },
      ]),
    ],
  });
  const play = await findAction("button", "Play voice message");
  const read = within(play);
  await read.findByText("5:11");
  expect(play.querySelector("audio[preload=metadata]")).toBeNull();
  const track = await playVoiceClip(play, first.url);
  Object.defineProperty(track, "duration", { configurable: true, value: 704 });
  fireEvent.ended(track);
  await waitFor(() => {
    expect(track.src).toBe(second.url);
  });
  track.currentTime = 1.5;
  fireEvent.timeUpdate(track);
  await read.findByText("5:10");
  fireEvent.ended(track);
  await read.findByText("5:11");
});

test("A voice note resumes the current recording and advances through its clips in one player", async () => {
  const clips = [
    attachment("trailhead.wav", "audio/wav"),
    attachment("summit.wav", "audio/wav"),
  ];
  serveUploaded(context, clips);
  await conversation(context, {
    chatEvents: [
      userRow([
        {
          type: "voice",
          clips: clips.map(({ id }) => {
            return { fileId: id };
          }),
        },
      ]),
    ],
  });
  const play = await findAction("button", "Play voice message");
  expect(
    queryAllByRoleFast("button").filter((control) => {
      return control.getAttribute("aria-label") === "Play voice message";
    }),
  ).toHaveLength(1);
  const read = within(play);
  // The first clip's final duration corrects the initial metadata.
  const lengths = [16, 9];
  for (const [i, audio] of Array.from(
    play.querySelectorAll("audio[preload=metadata]"),
  ).entries()) {
    Object.defineProperty(audio, "duration", {
      configurable: true,
      value: lengths[i],
    });
    fireEvent.durationChange(audio);
  }
  await read.findByText("0:25");
  const track = await playVoiceClip(play, clips[0]!.url);
  const pause = await findAction("button", "Pause voice message");
  track.currentTime = 7;
  fireEvent.timeUpdate(track);
  await read.findByText("0:07");
  click(pause);
  const resume = await findAction("button", "Play voice message");
  expect(resume).toHaveTextContent("0:07");
  expect(track.paused).toBeTruthy();
  await playVoiceClip(resume, clips[0]!.url);
  await findAction("button", "Pause voice message");
  expect(track.currentTime).toBe(7);
  Object.defineProperty(track, "duration", { configurable: true, value: 18 });
  fireEvent.ended(track);
  await waitFor(() => {
    return expect(track.src).toBe(clips[1]!.url);
  });
  track.currentTime = 4;
  fireEvent.timeUpdate(track);
  await read.findByText("0:22");
  Object.defineProperty(track, "duration", { configurable: true, value: 9 });
  fireEvent.ended(track);
  await expect(
    findAction("button", "Play voice message"),
  ).resolves.toHaveTextContent("0:27");
});

test("Retrying a voice draft preserves the paused position of the same recording in chat", async () => {
  const clip = attachment("standup.wav", "audio/wav");
  const voice = { type: "voice" as const, clips: [{ fileId: clip.id }] };
  serveUploaded(context, [clip]);
  await conversation(context, {
    chatEvents: [userRow([voice, { type: "text", text: "Daily update" }])],
    draft: {
      draftUserMessage: { version: 1, parts: [voice] },
      draftAttachments: null,
    },
  });
  const row = (await screen.findByText("Daily update")).closest(
    '[data-role="user"]',
  )!;
  const remove = await findAction("button", "Remove voice draft");
  const draft = remove.closest('[data-slot="composer-voice-draft"]')!;
  const sentPlayer = await findAction("button", "Play voice message", row);
  const draftPlayer = await findAction("button", "Play voice message", draft);
  const sentAudio = await playVoiceClip(sentPlayer, clip.url);
  sentAudio.currentTime = 5;
  fireEvent.timeUpdate(sentAudio);
  await within(sentPlayer).findByText("0:05");
  act(() => {
    sentAudio.pause();
  });
  await expect(
    findAction("button", "Play voice message", row),
  ).resolves.toHaveTextContent("0:05");

  const draftAudio = await playVoiceClip(draftPlayer, clip.url);
  fireEvent.error(draftAudio);
  act(() => {
    draftAudio.pause();
  });
  const retry = await findAction("button", "Retry voice playback", draft);
  await playVoiceClip(retry, clip.url);
  await expect(
    findAction("button", "Pause voice message", draft),
  ).resolves.toHaveTextContent("0:00");
  expect(sentPlayer).toHaveAttribute("aria-label", "Play voice message");
  expect(sentPlayer).toHaveTextContent("0:05");
  click(remove);
  await waitFor(() => {
    expect(draftAudio.src).toBe("");
  });
  await playVoiceClip(sentPlayer, clip.url);
  await expect(
    findAction("button", "Pause voice message", row),
  ).resolves.toHaveTextContent("0:05");
});

test("Leaving a chat on the second clip stops playback and replay starts at the first clip", async () => {
  const first = attachment("intro.wav", "audio/wav");
  const second = attachment("outro.wav", "audio/wav");
  serveUploaded(context, [first, second]);
  await conversation(context, {
    chatEvents: [
      userRow([
        { type: "voice", clips: [{ fileId: first.id }, { fileId: second.id }] },
      ]),
    ],
  });
  const play = await findAction("button", "Play voice message");
  const audio = await playVoiceClip(play, first.url);
  audio.currentTime = 12;
  fireEvent.ended(audio);
  await waitFor(() => {
    expect(audio.src).toBe(second.url);
  });
  audio.currentTime = 3;
  fireEvent.timeUpdate(audio);
  await within(play).findByText("0:15");

  click(screen.getByText("New chat", { selector: "a span" }));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(audio.paused).toBeTruthy();
    expect(audio.src).toBe("");
  });
  window.history.back();
  const replay = await findAction("button", "Play voice message");
  await playVoiceClip(replay, first.url);
  expect(replay).toHaveTextContent("0:00");
});
