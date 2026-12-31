import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import type { DesktopMenu } from "../../../lib/desktop-menu.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";
import { HttpResponse } from "msw";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { defaultPreferences } from "../../../mocks/handlers/api-user-preferences.ts";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import userEvent from "@testing-library/user-event";
import {
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, setupPage, fill } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_THREAD_ID,
  findNamedLink,
  getNamedButton,
  mockAttachmentChat,
  mockMessageArtifactDetails,
  queryNamedButton,
  artifactFile,
  ATTACHMENT_RUN_ID,
  findNamedButton,
  findNamedMenuItem,
} from "./chat-attachment-test-helpers.ts";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  artifactSummary,
  imageArtifactDetail,
  artifactRun,
  mockArtifactConversation,
  NAVIGATION_ARTIFACT_THREAD_ID,
} from "./chat-navigation-artifact-test-helpers.ts";
import { attachment } from "./attachment-preview-boundaries.ts";
import { openMessageFile } from "./chat-artifact-preview-test-helpers.ts";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
} from "./chat-capability-test-helpers.ts";

const context = testContext();

function twoImageChat(id = crypto.randomUUID()) {
  const names = ["quay.png", "harbor.png"];
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id,
        role: "user",
        content: "Inspect both stations",
        createdAt: "2026-03-10T01:00:00Z",
        fileParts: names.map((filename) => {
          return {
            type: "file",
            filenameSnapshot: filename,
            fileId: filename,
            contentType: "image/png",
          };
        }),
      },
    ],
  });
}

async function openFirstPhoto() {
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
  });
  click(await findNamedLink("Preview quay.png"));
  return await screen.findByTestId("artifact-sidebar");
}

test("Mac right-click on a neighboring thumbnail uses that original without changing the active preview", async () => {
  const show = vi.fn<DesktopMenu>().mockResolvedValue(undefined);
  desktop(undefined, show);
  twoImageChat();
  const sidebar = await openFirstPhoto();
  const other = await findNamedButton("2 / 2 · harbor.png", sidebar);
  fireEvent.contextMenu(other);
  expect(show).toHaveBeenCalledWith(
    ["preview", "-", "copyImage", "saveImage", "openFile", "reveal"],
    expect.objectContaining({ name: "harbor.png" }),
  );
  await expect(
    within(sidebar).findByRole("group", { name: "quay.png preview" }),
  ).resolves.toBeVisible();
  show.mockResolvedValueOnce({ action: "preview" });
  fireEvent.contextMenu(other);
  await expect(
    within(sidebar).findByRole("group", { name: "harbor.png preview" }),
  ).resolves.toBeVisible();
});

test("opens an uploaded photo and switches to its neighbor on browsers without URL.canParse", async () => {
  class BrowserURL extends URL {}
  Object.defineProperty(BrowserURL, "canParse", { value: undefined });
  vi.stubGlobal("URL", BrowserURL);
  twoImageChat();
  const sidebar = await openFirstPhoto();
  click(await findNamedButton("2 / 2 · harbor.png", sidebar));
  await expect(
    within(sidebar).findByRole("group", { name: "harbor.png preview" }),
  ).resolves.toBeVisible();
});

function watchGalleryReads() {
  const requests: string[] = [];
  context.mocks.api(chatThreadEventsContract.rows, ({ params, respond }) => {
    requests.push(params.threadId);
    return respond(200, {
      rows: [],
      cursor: { lastEventId: null, lastSeqId: 0 },
      hasMore: false,
    });
  });

  return requests;
}

test("a cold gallery link loads the selected upload and its neighbor without mounting Chat", async () => {
  const groupId = crypto.randomUUID();
  twoImageChat(groupId);

  const params = new URLSearchParams({
    pnl_type: "image",
    pnl_threadId: ATTACHMENT_THREAD_ID,
    pnl_groupId: groupId,
    pnl_imageId: "file:harbor.png",
  });
  await setupPage({ context, path: "/artifacts?" + params.toString() });
  const gallery = await screen.findByTestId("artifact-sidebar");
  await within(gallery).findByRole("group", { name: "harbor.png preview" });
  click(await findNamedButton("1 / 2 · quay.png", gallery));
  await within(gallery).findByRole("group", { name: "quay.png preview" });
  expect(screen.queryByRole("textbox", { name: "Message" })).toBeNull();
});

test("an independent gallery window resolves its own selected image without putting the grant in the address", async () => {
  const groupId = crypto.randomUUID();
  twoImageChat(groupId);
  const src = "https://media.example.test/photos/harbor.png?revision=2";
  context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
    return respond(200, {
      url: src,
      downloadUrl: src,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: null,
    });
  });
  const params = new URLSearchParams({
    pnl_type: "image",
    pnl_threadId: ATTACHMENT_THREAD_ID,
    pnl_groupId: groupId,
    pnl_imageId: "file:harbor.png",
  });
  const path = "/artifact-window?" + params.toString();
  await setupPage({ context, path });
  await expect(screen.findByAltText("harbor.png")).resolves.toHaveAttribute(
    "src",
    src,
  );
  expect(location.pathname + location.search).toBe(path);
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
});

test("a missing gallery stays unavailable after one catch-up", async () => {
  const requests = watchGalleryReads();
  const path =
    "/artifacts?pnl_type=image&pnl_threadId=" +
    ATTACHMENT_THREAD_ID +
    "&pnl_groupId=missing&pnl_imageId=file%3Aquay.png";
  await setupPage({ context, path });
  await screen.findByText("This artifact is no longer available.");
  expect(requests).toStrictEqual([ATTACHMENT_THREAD_ID]);
  expect(screen.queryByRole("textbox", { name: "Message" })).toBeNull();
});

test("a failed gallery catch-up settles to unavailable instead of staying busy", async () => {
  context.mocks.http.get("*" + chatThreadEventsContract.rows.path, () => {
    return HttpResponse.json(
      { error: "Internal error", message: "Database unavailable" },
      { status: 500 },
    );
  });

  const path =
    "/artifacts?pnl_type=image&pnl_threadId=" +
    ATTACHMENT_THREAD_ID +
    "&pnl_groupId=missing&pnl_imageId=file%3Aquay.png";
  await setupPage({ context, path });
  const message = await screen.findByText(
    "This artifact is no longer available.",
  );
  expect(message.closest("aside")).toHaveAttribute("aria-busy", "false");
});

test("the selected upload reopens on the artifact library from a fresh runtime without loading the source chat", async () => {
  twoImageChat();
  const first = await openFirstPhoto();
  const initial = new URLSearchParams(location.search);
  expect(initial.get("pnl_type")).toBe("image");
  expect(initial.get("pnl_threadId")).toBe(ATTACHMENT_THREAD_ID);
  expect(initial.get("pnl_groupId")).toBeTruthy();
  expect(initial.get("pnl_imageId")).toBe("file:quay.png");
  click(await findNamedButton("2 / 2 · harbor.png", first));
  await within(first).findByRole("group", { name: "harbor.png preview" });
  initial.set("pnl_imageId", "file:harbor.png");
  expect(new URLSearchParams(location.search)).toStrictEqual(initial);
  const path = "/artifacts" + location.search;
  cleanup();
  if (vi.isMockFunction(history.replaceState)) {
    vi.mocked(history.replaceState).mockRestore();
  }
  const requests = watchGalleryReads();
  await setupPage({ context: createTestRuntime(context), path });
  const gallery = await screen.findByTestId("artifact-sidebar");
  await within(gallery).findByRole("group", { name: "harbor.png preview" });
  click(await findNamedButton("1 / 2 · quay.png", gallery));
  await within(gallery).findByRole("group", { name: "quay.png preview" });
  expect(location.pathname).toBe("/artifacts");
  expect(new URLSearchParams(location.search).get("pnl_imageId")).toBe(
    "file:quay.png",
  );
  expect(screen.queryByRole("textbox", { name: "Message" })).toBeNull();
  expect(requests).toStrictEqual([]);
  click(await findNamedButton("Close artifact", gallery));
  expect(location.search).toBe("");
});

test("a queued upload and the next image share a gallery after the previous run ends", async () => {
  const original = {
    role: "user" as const,
    content: "Inspect the station",
    id: crypto.randomUUID(),
    runId: undefined,
    createdAt: "2026-03-10T01:00:00Z",
    fileParts: [
      {
        type: "file" as const,
        filenameSnapshot: "quay.png",
        fileId: "quay.png",
        contentType: "image/png",
      },
    ],
  };
  const claimedId = crypto.randomUUID();
  mockAttachmentChat(context, {
    chatEvents: [
      original,
      {
        role: "assistant",
        runId: crypto.randomUUID(),
        content: null,
        runLifecycleEvent: "completed",
        createdAt: "2026-03-10T01:00:01Z",
      },
      {
        ...original,
        id: claimedId,
        runId: ATTACHMENT_RUN_ID,
        revokesEventId: original.id,
        createdAt: "2026-03-10T01:00:02Z",
      },
      {
        role: "user",
        runId: ATTACHMENT_RUN_ID,
        content: "Compare with this one",
        createdAt: "2026-03-10T01:00:03Z",
        fileParts: [
          {
            type: "file",
            filenameSnapshot: "harbor.png",
            fileId: "harbor.png",
            contentType: "image/png",
          },
        ],
      },
    ],
  });
  const gallery = await openFirstPhoto();
  await within(gallery).findByRole("group", { name: "quay.png preview" });
  expect(new URLSearchParams(location.search).get("pnl_groupId")).toBe(
    claimedId,
  );
  click(await findNamedButton("2 / 2 · harbor.png", gallery));
  await within(gallery).findByRole("group", { name: "harbor.png preview" });
});

test("an open gallery keeps its turn snapshot until reopened after a new reply image arrives", async () => {
  const first = artifactFile("opening.png", { contentType: "image/png" });
  const later = artifactFile("later.png", { contentType: "image/png" });
  const events = [first, later].map((file, index) => {
    return {
      role: "assistant" as const,
      id: crypto.randomUUID(),
      seqId: index + 1,
      runId: ATTACHMENT_RUN_ID,
      runEventId: crypto.randomUUID(),
      sequenceNumber: index + 1,
      content: "[" + file.filename + "](" + file.url + ")",
      createdAt: "2026-03-10T00:00:0" + String(index) + "Z",
    };
  });
  const chatEvents = events.slice(0, 1);
  mockAttachmentChat(context, {
    chatEvents,
    artifacts: [first, later],
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  click(await findNamedLink(first.filename));
  const initial = await screen.findByTestId("artifact-sidebar");
  chatEvents.push(events[1]!);
  context.mocks.ably.trigger(
    "chatThreadMessageCreated:" + ATTACHMENT_THREAD_ID,
    { threadId: ATTACHMENT_THREAD_ID },
  );
  // The open modal keeps the transcript out of the accessibility tree.
  await screen.findByText(later.filename);
  expect(queryNamedButton("2 / 2 · later.png", initial)).toBeNull();
  click(await findNamedButton("Close artifact", initial));
  click(await findNamedLink(later.filename));
  const reopened = await screen.findByTestId("artifact-sidebar");
  click(await findNamedButton("1 / 2 · opening.png", reopened));
  await within(reopened).findByRole("group", { name: "opening.png preview" });
  expect(location.search).not.toContain("https");
  history.back();
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });
  history.forward();
  await screen.findByRole("group", { name: "opening.png preview" });
});

test("a gallery on a later transcript page includes the whole reply across sequence gaps", async () => {
  const first = artifactFile("route.png", { contentType: "image/png" });
  const second = artifactFile("arrival.png", { contentType: "image/png" });
  const next = artifactFile("other.png", { contentType: "image/png" });
  const earlier = Array.from({ length: 24 }, (_, index) => {
    return {
      role: "assistant" as const,
      content: "Earlier response " + index,
      runEventId: crypto.randomUUID(),
      runId: crypto.randomUUID(),
      seqId: index + 1,
      createdAt: new Date(Date.UTC(2026, 2, 10, 0, index)).toISOString(),
    };
  });
  const start = crypto.randomUUID();
  mockAttachmentChat(context, {
    chatEvents: [
      ...earlier,
      {
        role: "assistant",
        id: start,
        runId: ATTACHMENT_RUN_ID,
        seqId: 50,
        content: "[Route](" + first.url + ")",
        createdAt: "2026-03-10T01:00:00Z",
      },
      {
        role: "assistant",
        runId: ATTACHMENT_RUN_ID,
        seqId: 70,
        content: "[Arrival](" + second.url + ")",
        createdAt: "2026-03-10T01:01:00Z",
      },
      {
        role: "assistant",
        runId: ATTACHMENT_RUN_ID,
        seqId: 90,
        content: null,
        runLifecycleEvent: "completed",
        createdAt: "2026-03-10T01:02:00Z",
      },
      {
        role: "assistant",
        runId: crypto.randomUUID(),
        seqId: 95,
        runEventId: crypto.randomUUID(),
        content: "[Next route](" + next.url + ")",
        createdAt: "2026-03-10T01:03:00Z",
      },
    ],
    artifacts: [first, second, next],
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  click(await findNamedLink("Arrival"));
  const gallery = await screen.findByTestId("artifact-sidebar");
  expect(new URLSearchParams(location.search).get("pnl_groupId")).toBe(start);
  expect(queryNamedButton("3 / 3 · other.png", gallery)).toBeNull();
  click(await findNamedButton("1 / 2 · route.png", gallery));
  await within(gallery).findByRole("group", { name: "route.png preview" });
});

test("the same photo opens in its clicked message group without reading either thread list", async () => {
  const parts = (names: string[]) => {
    return names.map((filename) => {
      return {
        type: "file" as const,
        filenameSnapshot: filename,
        fileId: filename,
        contentType: "image/png",
      };
    });
  };
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "user",
        content: "First pair",
        runId: ATTACHMENT_RUN_ID,
        createdAt: "2026-03-10T01:00:00Z",
        fileParts: parts(["same.png", "first-next.png"]),
      },
      {
        role: "assistant",
        content: "Read the first pair",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "first-pair-response",
        sequenceNumber: 1,
        createdAt: "2026-03-10T01:01:00Z",
      },
      {
        role: "user",
        content: "Second pair",
        runId: "d0000000-0000-4000-a000-000000000082",
        createdAt: "2026-03-10T01:02:00Z",
        fileParts: parts(["same.png", "second-next.png"]),
      },
    ],
  });
  const listRequests: string[] = [];
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    listRequests.push("catalog");
    return respond(200, { artifacts: [], nextCursor: null });
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  const secondMessage = (
    await findNamedLink("Preview second-next.png")
  ).closest<HTMLElement>('[data-role="user"]')!;
  click(await findNamedLink("Preview same.png", secondMessage));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  click(await findNamedButton("2 / 2 · second-next.png", sidebar));
  await expect(
    within(sidebar).findByRole("group", {
      name: "second-next.png preview",
    }),
  ).resolves.toBeVisible();
  click(await findNamedButton("1 / 2 · same.png", sidebar));
  await expect(
    within(sidebar).findByRole("group", { name: "same.png preview" }),
  ).resolves.toBeVisible();
  expect(listRequests).toStrictEqual([]);
});

test("the card and panel each read image details once across neighbor navigation", async () => {
  const id = "a7000000-0000-4000-a000-000000000c61";
  const first = artifactReferencePath(id);
  const second = artifactFile("neighbor.png", {
    url: artifactReferencePath("a7000000-0000-4000-a000-000000000c62"),
    contentType: "image/png",
  });
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "assistant",
        content: `Open the [blueprint](${first}) or ![neighbor](${second.url}).`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "two-blueprints",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
  });
  const queries: string[] = [];
  mockMessageArtifactDetails(context, (url) => {
    queries.push(url);
    return [
      artifactFile("blueprint.png", { url: first, contentType: "image/png" }),
      second,
    ];
  });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    const url =
      "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3MoAAAAASUVORK5CYII=";
    return respond(200, {
      url,
      downloadUrl: url,
      expiresAt: "2099-01-01T00:00:00Z",
      filename: "blueprint.png",
      contentType: "image/png",
      target: { kind: "file", id },
    });
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  await waitFor(() => {
    expect(
      document.querySelector('[data-role="assistant"] img[alt="neighbor.png"]'),
    ).toBeInTheDocument();
  });
  click(await findNamedLink("blueprint"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(sidebar).findByRole("group", { name: "blueprint.png preview" }),
  ).resolves.toBeVisible();
  click(await findNamedButton("2 / 2 · neighbor.png", sidebar));
  await expect(
    within(sidebar).findByRole("group", { name: "neighbor.png preview" }),
  ).resolves.toBeVisible();
  click(await findNamedButton("1 / 2 · blueprint.png", sidebar));
  await expect(
    within(sidebar).findByRole("group", { name: "blueprint.png preview" }),
  ).resolves.toBeVisible();
  expect(
    queries.filter((url) => {
      return new URL(url, location.origin).pathname === first;
    }),
  ).toHaveLength(2);
  expect(
    queries.filter((url) => {
      return new URL(url, location.origin).pathname === second.url;
    }),
  ).toHaveLength(2);
});

test("opening the same signed original via either link reads its details for each panel lifetime", async () => {
  const path = "/api/web/file-url?file_id=file-blueprint&filename=Plan.png";
  const apiLink = "https://api.okou.ai" + path;
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "assistant",
        content: `Use the [floor plan](${path}) or its [original file](${apiLink}).`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "plan-upload-links",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
  });
  const queries: string[] = [];
  mockMessageArtifactDetails(context, (url) => {
    queries.push(url);
    return [artifactFile("Plan.png", { url, contentType: "image/png" })];
  });
  const original = "https://media.example.test/authorized-plan.png";
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    expect(query.file_id).toBe("file-blueprint");
    return respond(200, {
      url: original,
      downloadUrl: original,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: null,
    });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/chats/" + ATTACHMENT_THREAD_ID,
  });
  for (const label of ["floor plan", "original file"]) {
    const reads = queries.length;
    click(await findNamedLink(label));
    const viewer = await screen.findByTestId("artifact-sidebar");
    await waitFor(() => {
      expect(
        within(viewer).getByTestId("artifact-sidebar-body-image"),
      ).toHaveAttribute("src", original);
    });
    expect(queries).toHaveLength(reads + 1);
    click(await findNamedButton("Close artifact", viewer));
  }
});

test("artifact-image-viewer-001 waits for decoded pixels despite knowing the first photo's size", async () => {
  twoImageChat();
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const url = "https://media.example.test/stations/" + query.file_id;
    return respond(200, {
      url,
      downloadUrl: url,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: null,
    });
  });
  const decoded = context.mocks.deferred<void>();
  vi.spyOn(HTMLImageElement.prototype, "decode").mockImplementation(function (
    this: HTMLImageElement,
  ) {
    return this.alt === "quay.png" &&
      this.closest('[data-testid="artifact-sidebar"]')
      ? decoded.promise
      : Promise.resolve();
  });
  const viewer = await openFirstPhoto();
  const picture = await within(viewer).findByAltText("quay.png");
  Object.defineProperties(picture, {
    naturalWidth: { configurable: true, value: 1280 },
    naturalHeight: { configurable: true, value: 960 },
  });
  fireEvent.load(picture);
  expect(picture).not.toBeVisible();
  const loading = within(viewer).getByRole("status", {
    name: "Loading artifacts",
  });
  expect(loading).toBeVisible();
  decoded.resolve();
  await waitFor(() => {
    return expect(picture).toBeVisible();
  });
  expect(loading).not.toBeInTheDocument();
  expect(getNamedButton("1 / 2 · quay.png", viewer)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  expect(getNamedButton("2 / 2 · harbor.png", viewer)).toBeEnabled();
});

// happy-dom's computed style does not inherit custom properties.
function inheritedProperty(element: HTMLElement, property: string): string {
  for (
    let node: HTMLElement | null = element;
    node;
    node = node.parentElement
  ) {
    const value = node.style.getPropertyValue(property);
    if (value) {
      return value;
    }
  }
  return "";
}

test("artifact-image-viewer-003 enlarges a small photo toward the sidebar's size, at most twice its natural width", async () => {
  twoImageChat();
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const url = "https://media.example.test/stations/" + query.file_id;
    return respond(200, {
      url,
      downloadUrl: url,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: null,
    });
  });
  const decoded = context.mocks.deferred<void>();
  vi.spyOn(HTMLImageElement.prototype, "decode").mockImplementation(() => {
    return decoded.promise;
  });
  const viewer = await openFirstPhoto();
  const picture = await within(viewer).findByAltText("quay.png");
  Object.defineProperties(picture, {
    naturalWidth: { configurable: true, value: 400 },
    naturalHeight: { configurable: true, value: 300 },
  });
  decoded.resolve();
  await waitFor(() => {
    return expect(picture).toBeVisible();
  });
  expect(inheritedProperty(picture, "--zoomable-image-aspect-ratio")).toBe(
    "400 / 300",
  );
  expect(inheritedProperty(picture, "--zoomable-image-max-width")).toBe(
    "800px",
  );
});

test("artifact-image-viewer-002 keeps keyboard focus through the next photo's URL and decoding", async () => {
  twoImageChat();
  const secondUrl = context.mocks.deferred<void>();
  const secondDecode = context.mocks.deferred<void>();
  context.mocks.api(webFilesContract.fileUrl, async ({ query, respond }) => {
    if (query.file_id === "harbor.png") {
      await secondUrl.promise;
    }
    const url = "https://media.example.test/photos/" + query.file_id;
    return respond(200, {
      url,
      downloadUrl: url,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: "https://a.okou.io/" + query.file_id,
    });
  });
  vi.spyOn(HTMLImageElement.prototype, "decode").mockImplementation(function (
    this: HTMLImageElement,
  ) {
    return this.alt === "harbor.png" &&
      this.closest('[data-testid="artifact-sidebar"]')
      ? secondDecode.promise
      : Promise.resolve();
  });
  const viewer = await openFirstPhoto();
  const first = await within(viewer).findByAltText("quay.png");
  await waitFor(() => {
    return expect(first).toBeVisible();
  });
  const user = userEvent.setup({ delay: null });
  await user.click(
    within(viewer).getByRole("group", { name: "quay.png preview" }),
  );
  await user.keyboard("{ArrowRight}");
  const next = await within(viewer).findByRole("group", {
    name: "harbor.png preview",
  });
  expect(next).toHaveFocus();
  expect(within(viewer).queryByAltText("quay.png")).not.toBeInTheDocument();
  expect(
    within(next).getByRole("status", { name: "Loading artifacts" }),
  ).toBeVisible();
  const popout = await findFastControl("link", "Open in a new window", viewer);
  expect(popout).toHaveAttribute("target", "_blank");
  const address = new URL(popout.getAttribute("href")!, location.origin);
  expect(address.pathname).toBe("/artifact-window");
  expect(address.searchParams.get("pnl_imageId")).toBe("file:harbor.png");
  expect(getNamedButton("Enter fullscreen", viewer)).toBeEnabled();
  secondUrl.resolve();
  const photo = await waitFor(() => {
    const image = within(viewer).getByTestId("artifact-sidebar-body-image");
    expect(image).toHaveAttribute(
      "src",
      "https://media.example.test/photos/harbor.png",
    );
    return image;
  });
  expect(photo).not.toBeVisible();
  expect(
    queryFastControl("link", "Open in a new window", viewer),
  ).toHaveAttribute("href", "https://a.okou.io/harbor.png");
  secondDecode.resolve();
  await waitFor(() => {
    return expect(photo).toBeVisible();
  });
  expect(within(next).queryByRole("status")).not.toBeInTheDocument();
  expect(next).toHaveFocus();
});

test("The sidebar applies continuous zoom for buttons and modified wheel gestures", async () => {
  twoImageChat();
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const url = "https://media.example.test/photos/" + query.file_id;
    return respond(200, {
      url,
      downloadUrl: url,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: null,
    });
  });
  const viewer = await openFirstPhoto();
  const photo = await within(viewer).findByAltText("quay.png");
  const zoom = within(viewer);
  await expect(zoom.findByText("100%")).resolves.toBeInTheDocument();
  const increase = getNamedButton("Zoom in", viewer);
  const decrease = getNamedButton("Zoom out", viewer);
  const reset = getNamedButton("Reset zoom", viewer);
  click(increase);
  expect(zoom.getByText("112%")).toBeInTheDocument();
  const original = location.href;
  const reader = await findFastControl("link", "Open in a new window", viewer);
  expect(reader.getAttribute("href")).toContain("pnl_imageId=file%3Aquay.png");
  click(getNamedButton("Enter fullscreen", viewer));
  expect(zoom.getByAltText("quay.png")).toBe(photo);
  expect(zoom.getByText("112%")).toBeInTheDocument();
  expect(location.href).toBe(original);
  click(getNamedButton("Exit fullscreen", viewer));
  expect(zoom.getByText("112%")).toBeInTheDocument();
  expect(location.href).toBe(original);
  click(decrease);
  expect(zoom.getByText("100%")).toBeInTheDocument();
  const wheel = (deltaY: number, opts: WheelEventInit = { ctrlKey: true }) => {
    // Happy DOM lacks WheelEvent. Preserve the pointer modifiers and wheel units.
    const event = new MouseEvent("wheel", {
      bubbles: true,
      cancelable: true,
      ...opts,
    });
    Object.defineProperties(event, {
      deltaX: { value: 0 },
      deltaY: { value: deltaY },
      deltaMode: { value: opts.deltaMode ?? 0 },
    });
    fireEvent(photo, event);
  };
  wheel(-1);
  expect(zoom.getByText("101%")).toBeInTheDocument();
  for (let i = 1; i < 20; i++) {
    wheel(-1);
  }
  expect(zoom.getByText("120%")).toBeInTheDocument();
  for (const [delta, opts, level] of [
    [-20, { ctrlKey: true }, "120%"],
    [-16, { metaKey: true }, "115%"],
    [-1, { ctrlKey: true, deltaMode: 1 }, "115%"],
    [0, { ctrlKey: true }, "100%"],
    [-20, {}, "100%"],
  ] as const) {
    click(reset);
    wheel(delta, opts);
    expect(zoom.getByText(level)).toBeInTheDocument();
  }
  wheel(100_000);
  expect(zoom.getByText("10%")).toBeInTheDocument();
  await waitFor(() => {
    return expect(getNamedButton("Zoom out", viewer)).toBeDisabled();
  });
  wheel(-100_000);
  await waitFor(() => {
    return expect(getNamedButton("Zoom in", viewer)).toBeDisabled();
  });
  expect(zoom.getByText("300%")).toBeInTheDocument();
  click(reset);
  expect(zoom.getByText("100%")).toBeInTheDocument();
});

const title = "Private courtyard",
  filename = "Private courtyard.png",
  fileId = "fafecafe-0123-4000-a000-002233445599",
  artifactId = "edbb2135-582d-4ec1-900e-228134211234",
  reference = "b3c8p9t7xu.png";

const locationUrl = "https://app.okou.ai/artifacts/" + reference,
  authorized =
    "https://artwork.r2.cloudflarestorage.com/private/courtyard.png?X-Amz-Signature=local-fixture";

function privateArtwork() {
  const reply = context.mocks.deferred<void>(),
    asked = context.mocks.deferred<void>();
  const summary = {
    ...artifactSummary(artifactId, "image", title),
    thumbnail: { url: locationUrl },
  };
  const detail = imageArtifactDetail(summary, {
    fileId,
    filename,
    url: locationUrl,
  });
  mockArtifactConversation(context, {
    catalog: [summary],
    details: new Map([[artifactId, detail]]),
    artifactRuns: () => {
      return [
        artifactRun({
          fileId,
          artifactId,
          filename,
          contentType: "image/png",
          url: locationUrl,
        }),
      ];
    },
  });
  context.mocks.api(
    artifactReferencesContract.resolve,
    async ({ params, respond }) => {
      if (params.reference !== reference) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown artwork" },
        });
      }
      if (!asked.settled()) {
        asked.resolve();
      }
      await reply.promise;
      return respond(200, {
        url: authorized,
        downloadUrl: authorized,
        downloadAllowed: true,
        expiresAt: "2099-01-01T00:00:00Z",
        filename,
        contentType: "image/png",
        target: { kind: "file", id: fileId },
      });
    },
  );
  context.mocks.api(
    artifactLibraryPreviewsContract.resolve,
    async ({ body, respond }) => {
      expect(body.expected).toStrictEqual([
        { id: artifactId, url: locationUrl },
      ]);
      await reply.promise;
      return respond(200, {
        previews: [
          {
            artifactId,
            url: authorized,
            contentType: "image/png",
            expiresAt: "2099-01-01T00:00:00Z",
          },
        ],
      });
    },
  );
  return { asked, reply };
}

async function open() {
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/chats/" + NAVIGATION_ARTIFACT_THREAD_ID,
  });
}

function thumbnail(row: HTMLElement, width: number) {
  const image = row.querySelector("img");
  expect(image).toBeInTheDocument();
  expect(image?.src).toContain("/cdn-cgi/image/");
  expect(
    image?.src.split("/cdn-cgi/image/")[1]?.split("/")[0]?.split(","),
  ).toContain("width=" + width);
  expect(image?.src).toContain("/" + authorized);
}

test("Private courtyard is available from the chat's artifacts after an empty workspace search for its title", async () => {
  const grant = privateArtwork();
  grant.reply.resolve();
  await open();
  click(await findFastControl("button", "Search workspace"));
  const dialog = await screen.findByRole("dialog");
  const box = within(dialog).getByRole("combobox");
  await fill(box, title);
  await expect(
    within(dialog).findByText("No results found"),
  ).resolves.toBeVisible();
  fireEvent.keyDown(box, { key: "Escape" });
  click(await findFastControl("button", "Artifacts and chats"));
  const catalog = await screen.findByRole("dialog", {
    name: "Artifacts and chats",
  });
  await expect(within(catalog).findByText(title)).resolves.toBeVisible();
});

test("thread-resource-thumbnails-001 The private image from the conversation’s resource list opens with its authorized source", async () => {
  const grant = privateArtwork();
  await open();
  click(await findFastControl("button", "Artifacts and chats"));
  const panel = await screen.findByRole("dialog", {
    name: "Artifacts and chats",
  });
  const resource = await within(panel).findByText(title);
  expect(resource.closest("button")?.querySelector("img")).toBeNull();
  click(resource);
  await grant.asked.promise;
  const preview = await screen.findByTestId("artifact-sidebar");
  click(await findFastControl("button", "Back to all artifacts", preview));
  const returned = await screen.findByTestId("thread-sidebar-artifacts");
  const entry = (await within(returned).findByText(title)).closest("button")!;
  expect(entry).toBeVisible();
  expect(
    entry.querySelector('[data-testid="artifact-catalog-thumbnail"]'),
  ).toBeNull();
  grant.reply.resolve();
  await waitFor(() => {
    return thumbnail(entry, 640);
  });
  click(entry);
  const original = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(
      Array.from(original.querySelectorAll("img")).map((img) => {
        return img.src;
      }),
    ).toContain(authorized);
  });
});

test("Delete follows the selected gallery image when the previous ownership check finishes late", async () => {
  const first = artifactFile("first.png", {
    artifactId: crypto.randomUUID(),
    contentType: "image/png",
  });
  const second = artifactFile("second.png", {
    artifactId: crypto.randomUUID(),
    contentType: "image/png",
  });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const returned = context.mocks.deferred<void>();
  context.mocks.api(
    artifactCatalogContract.get,
    async ({ params, respond }) => {
      const photo = params.artifactId === first.artifactId ? first : second;
      if (photo === first) {
        started.resolve();
        await release.promise;
        returned.resolve();
      }
      return respond(
        200,
        imageArtifactDetail(
          artifactSummary(params.artifactId, "image", photo.filename),
          {
            fileId: crypto.randomUUID(),
            filename: photo.filename,
            url: photo.url,
          },
        ),
      );
    },
  );
  context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
    expect(params.artifactId).toBe(second.artifactId);
    return respond(200, { deleted: true });
  });

  const sidebar = await openMessageFile(context, first, {
    relatedFiles: [second],
  });
  await started.promise;
  click(await findNamedButton("2 / 2 · second.png", sidebar));
  await within(sidebar).findByRole("group", { name: "second.png preview" });
  click(await findNamedButton("More artifact actions", sidebar));
  await findNamedMenuItem("Delete");
  release.resolve();
  await returned.promise;
  click(await findNamedMenuItem("Delete"));
  const confirmation = await screen.findByRole("dialog", {
    name: "Delete second.png?",
  });
  click(getNamedButton("Delete", confirmation));
  await screen.findByText("Artifact deleted");
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });
});

async function gallery() {
  const files = ["first.png", "second.png", "third.png"].map((name) => {
    return artifactFile(name, { contentType: "image/png" });
  });
  await openMessageFile(context, files[0]!, { relatedFiles: files.slice(1) });
  const owner = await screen.findByRole("group", { name: "first.png preview" });
  owner.focus();
  return owner;
}

async function chatWithImageActions(
  overrides: Partial<Record<FeatureSwitchKey, boolean>> = {},
) {
  const first = artifactFile("first.png", { contentType: "image/png" });
  const report = artifactFile("report.pdf", { contentType: "application/pdf" });
  const second = artifactFile("second.png", { contentType: "image/png" });
  context.mocks.http.get(first.url, () => {
    return new HttpResponse(null, { headers: { "Content-Type": "image/png" } });
  });
  mockAttachmentChat(context, {
    artifacts: [first, report, second],
    chatEvents: [
      {
        role: "assistant",
        content: [
          `![first.png](${first.url})`,
          `[report.pdf](${report.url})`,
          `[second.png](${second.url})`,
        ].join("\n\n"),
        runId: ATTACHMENT_RUN_ID,
        runEventId: "deliverable",
        sequenceNumber: 1,
        createdAt: "2026-03-11T08:30:00Z",
      },
    ],
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    featureSwitches: {
      [FeatureSwitchKey.ChatMediaGallery]: true,
      ...overrides,
    },
  });
  return await screen.findByAltText("first.png");
}

test("the gallery keeps its original link without the image preview switch", async () => {
  const image = await chatWithImageActions({
    [FeatureSwitchKey.ImagePreviewMode]: false,
  });
  expect(queryNamedButton("View image")).toBeNull();
  expect(queryNamedButton("Open in sidebar")).toBeNull();
  click(image);
  await screen.findByRole("group", { name: "first.png preview" });
  expect(
    screen.queryByRole("dialog", { name: "first.png preview" }),
  ).toBeNull();
});

test("one image action group lets the user quote and enlarge independently", async () => {
  await chatWithImageActions({ [FeatureSwitchKey.ChatMediaQuote]: true });
  const actions = await screen.findByRole("group", { name: "first.png" });
  click(await findNamedButton("Quote first.png", actions));
  await expect(findNamedButton("Remove first.png")).resolves.toBeEnabled();
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  await expect(
    findNamedButton("Open in sidebar", actions),
  ).resolves.toBeEnabled();
  click(await findNamedButton("View image", actions));
  await expect(
    screen.findByRole("dialog", { name: "first.png preview" }),
  ).resolves.toBeInTheDocument();
});

test("The chat panel toggle leaves image dialogs dismissible", async () => {
  twoImageChat();
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
    },
  });
  click(await findNamedLink("Preview quay.png"));
  const dialog = await screen.findByRole("dialog", {
    name: "quay.png preview",
  });
  click(await findNamedButton("Close artifact", dialog));
  await expect(findNamedButton("Toggle right panel")).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
  expect(dialog).not.toBeInTheDocument();
});

async function openChatSettings() {
  click(await screen.findByLabelText("Test User"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(getNamedButton("Chat", settings));
  await within(settings).findByRole("heading", { name: "Chat" });
  return settings;
}

test("Chat settings and the image toolbar share the preview choice across reloads", async () => {
  const { started, release, finished } = delaySidebarSave();
  await chatWithImageActions();
  const settings = await openChatSettings();
  const choices = within(settings).getByRole("group", {
    name: "Image preview",
  });
  expect(getNamedButton("Dialog", choices)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  const sidebar = getNamedButton("Sidebar", choices);
  click(sidebar);
  await started.promise;
  expect(sidebar).toHaveAttribute("aria-pressed", "true");
  click(getNamedButton("Close", settings));

  click(await screen.findByAltText("first.png"));
  await screen.findByRole("group", { name: "first.png preview" });
  expect(
    screen.queryByRole("dialog", { name: "first.png preview" }),
  ).toBeNull();
  release.resolve();
  await finished.promise;
  cleanup();

  await setupPage({
    context: createTestRuntime(context),
    path: "/chats/" + ATTACHMENT_THREAD_ID + "?settings=chat",
    featureSwitches: { [FeatureSwitchKey.ChatMediaGallery]: true },
  });
  const restored = await screen.findByRole("dialog", { name: "Settings" });
  await expect(findNamedButton("Sidebar", restored)).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(getNamedButton("Close", restored));
  click(await findNamedButton("View image"));
  const preview = await screen.findByRole("dialog", {
    name: "first.png preview",
  });
  click(getNamedButton("Close artifact", preview));

  const reopened = await openChatSettings();
  expect(getNamedButton("Dialog", reopened)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("Chat settings hide the image preview choice when the switch is off", async () => {
  await setupPage({
    context,
    path: "/?settings=chat",
    featureSwitches: { [FeatureSwitchKey.ImagePreviewMode]: false },
  });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await expect(findNamedButton("Enter", settings)).resolves.toBeInTheDocument();
  expect(within(settings).queryByText("Image preview")).toBeNull();
});

test("the gallery and library share the dialog choice across page reloads while enabled", async () => {
  context.mocks.data.userPreferences({ imagePreviewMode: "sidebar" });
  const first = await chatWithImageActions();
  click(first);
  const sidebarPreview = await screen.findByTestId("artifact-sidebar");
  await within(sidebarPreview).findByRole("group", {
    name: "first.png preview",
  });
  expect(
    screen.queryByRole("dialog", { name: "first.png preview" }),
  ).toBeNull();
  click(await findNamedButton("Close artifact", sidebarPreview));
  await waitFor(() => {
    expect(sidebarPreview).not.toBeInTheDocument();
  });
  click(await findNamedButton("View image"));
  const dialog = await screen.findByRole("dialog", {
    name: "first.png preview",
  });
  click(await findNamedButton("Close artifact", dialog));
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });
  cleanup();

  privateArtwork().reply.resolve();
  const path = "/artifacts?pnl_type=artifact&pnl_artifactId=" + artifactId;
  await setupPage({
    context: createTestRuntime(context),
    path,
  });
  const image = await screen.findByRole("dialog", {
    name: filename + " preview",
  });
  expect(image).toHaveAttribute("data-mode", "windowed");
  cleanup();

  await setupPage({
    context: createTestRuntime(context),
    featureSwitches: { [FeatureSwitchKey.ImagePreviewMode]: false },
    path,
  });
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await expect(
    findNamedButton("Enter fullscreen", sidebar),
  ).resolves.toBeEnabled();
  expect(
    screen.queryByRole("dialog", { name: filename + " preview" }),
  ).toBeNull();
});

function delaySidebarSave() {
  const prefs = {
    ...defaultPreferences(),
    timezone: "UTC",
    locale: "en-US" as const,
  };
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const finished = context.mocks.deferred<void>();
  const saved = context.mocks.deferred<void>();
  context.mocks.api(userPreferencesContract.get, ({ respond }) => {
    return respond(200, prefs);
  });
  context.mocks.api(
    userPreferencesContract.update,
    async ({ body, respond, withSignal }) => {
      if (body.imagePreviewMode === "sidebar") {
        started.resolve();
        await withSignal(release.promise)
          .then(() => {
            Object.assign(prefs, body);
          })
          .finally(() => {
            finished.resolve();
          });
      } else {
        Object.assign(prefs, body);
        if (body.imagePreviewMode === "dialog") {
          saved.resolve();
        }
      }
      return respond(200, prefs);
    },
  );
  return { started, release, finished, saved, prefs };
}

test("a sidebar choice survives leaving chat for the library during the save", async () => {
  privateArtwork().reply.resolve();
  const { started, release, finished } = delaySidebarSave();
  await chatWithImageActions();
  click(await findNamedButton("Open in sidebar"));
  await screen.findByRole("group", { name: "first.png preview" });
  await started.promise;
  click(await findNamedButton("Close artifact"));
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });
  click(await findFastControl("link", "Artifacts"));
  await screen.findByText(title);
  release.resolve();
  await finished.promise;
  cleanup();

  const path = "/artifacts?pnl_type=artifact&pnl_artifactId=" + artifactId;
  await setupPage({
    context: createTestRuntime(context),
    path,
  });
  await screen.findByRole("group", { name: filename + " preview" });
  expect(
    screen.queryByRole("dialog", { name: filename + " preview" }),
  ).toBeNull();
});

test("a slow sidebar save leaves the latest dialog choice visible and persisted", async () => {
  const { started, release, saved, prefs } = delaySidebarSave();
  await chatWithImageActions();
  click(await findNamedButton("Open in sidebar"));
  await started.promise;
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await within(sidebar).findByRole("group", { name: "first.png preview" });
  click(await findNamedButton("Close artifact", sidebar));
  click(await findNamedButton("View image"));
  const dialog = await screen.findByRole("dialog", {
    name: "first.png preview",
  });
  release.resolve();
  await saved.promise;
  expect(prefs.imagePreviewMode).toBe("dialog");
  expect(dialog).toBeInTheDocument();
});

test("keyboard enlargement focuses the image, supports arrows and returns focus on Escape", async () => {
  await chatWithImageActions();
  const button = await findNamedButton("View image");
  button.focus();
  await userEvent.keyboard("{Enter}");
  const dialog = await screen.findByRole("dialog", {
    name: "first.png preview",
  });
  const owner = await within(dialog).findByRole("group", {
    name: "first.png preview",
  });
  await waitFor(() => {
    expect(owner).toHaveFocus();
  });
  await userEvent.keyboard("{ArrowRight}");
  await within(dialog).findByRole("group", { name: "second.png preview" });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(button).toHaveFocus();
  });
  expect(dialog).not.toBeInTheDocument();
});

test("clicking the image defaults to a dialog and follows explicit choices in both directions", async () => {
  const photo = await chatWithImageActions();
  await findNamedButton("Open in sidebar");
  await findNamedButton("View image");
  click(photo);
  const dialog = await screen.findByRole("dialog", {
    name: "first.png preview",
  });
  expect(dialog).toHaveAttribute("data-mode", "windowed");
  click(await findNamedButton("Enter fullscreen", dialog));
  await waitFor(() => {
    expect(dialog).toHaveAttribute("data-mode", "fullscreen");
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).toHaveAttribute("data-mode", "windowed");
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });

  click(await findNamedLink("report.pdf"));
  const report = await screen.findByTestId("artifact-sidebar");
  await expect(
    findNamedButton("Enter fullscreen", report),
  ).resolves.toBeEnabled();
  click(await findNamedButton("Close artifact", report));

  click(await findNamedLink("second.png"));
  const second = await screen.findByRole("dialog", {
    name: "second.png preview",
  });
  click(await findNamedButton("Close artifact", second));
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });

  click(await findNamedButton("Open in sidebar"));
  await screen.findByRole("group", { name: "first.png preview" });
  expect(
    screen.queryByRole("dialog", { name: "first.png preview" }),
  ).toBeNull();
  click(await findNamedButton("Close artifact"));
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });

  click(await findNamedLink("second.png"));
  await screen.findByRole("group", { name: "second.png preview" });
  expect(
    screen.queryByRole("dialog", { name: "second.png preview" }),
  ).toBeNull();
  click(await findNamedButton("Close artifact"));
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });

  click(await findNamedButton("View image"));
  const enlarged = await screen.findByRole("dialog", {
    name: "first.png preview",
  });
  expect(enlarged).toHaveAttribute("data-mode", "windowed");
});

test("a single image has no thumbnail strip or navigation buttons", async () => {
  const sidebar = await openMessageFile(
    context,
    artifactFile("solo.png", { contentType: "image/png" }),
  );
  const panel = within(sidebar);
  await panel.findByRole("group", { name: "solo.png preview" });
  expect(panel.queryByText("1 / 1")).toBeNull();
  expect(queryNamedButton("1 / 1 · solo.png", sidebar)).toBeNull();
  expect(queryNamedButton("Next image artifact", sidebar)).toBeNull();
  expect(queryNamedButton("Previous image artifact", sidebar)).toBeNull();
});

test("the panel jumps across a reply and keeps the selected thumbnail in sync with both keyboard targets", async () => {
  const files = ["first.png", "second.png", "third.png"].map((name) => {
    return artifactFile(name, { contentType: "image/png" });
  });
  const sidebar = await openMessageFile(context, files[0]!, {
    relatedFiles: files.slice(1),
  });
  const panel = within(sidebar);
  await expect(
    findNamedButton("1 / 3 · first.png", sidebar),
  ).resolves.toHaveAttribute("aria-pressed", "true");
  expect(queryNamedButton("Next image artifact", sidebar)).toBeNull();
  await userEvent.click(getNamedButton("3 / 3 · third.png", sidebar));
  await panel.findByRole("group", { name: "third.png preview" });
  expect(getNamedButton("3 / 3 · third.png", sidebar)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  expect(queryNamedButton("Previous image artifact", sidebar)).toBeNull();
  expect(panel.getByRole("heading", { name: "third.png" })).toBeInTheDocument();
  expect(panel.getByText("3 / 3")).toHaveRole("status");
  const selected = location.search;
  await userEvent.keyboard("{ArrowLeft}");
  const canvas = await panel.findByRole("group", {
    name: "second.png preview",
  });
  expect(getNamedButton("2 / 3 · second.png", sidebar)).toHaveFocus();
  canvas.focus();
  await userEvent.keyboard("{ArrowRight}");
  await panel.findByRole("group", { name: "third.png preview" });
  expect(getNamedButton("3 / 3 · third.png", sidebar)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  expect(location.search).toBe(selected);
});

test("chat-image-navigation-shortcuts-001 the last image bounds arrow navigation", async () => {
  await gallery();
  await userEvent.keyboard("{ArrowRight}");
  await screen.findByRole("group", { name: "second.png preview" });
  await userEvent.keyboard("{ArrowRight}");
  const last = await screen.findByRole("group", { name: "third.png preview" });
  await userEvent.keyboard("{ArrowRight}");
  expect(last).toHaveAccessibleName("third.png preview");
  await userEvent.keyboard("{ArrowLeft}");
  await screen.findByRole("group", { name: "second.png preview" });
});

test("chat-image-navigation-shortcuts-007 modifiers, menus and fullscreen focus determine which gallery receives arrows", async () => {
  const stage = await gallery();
  for (const key of ["Alt", "Control", "Meta", "Shift"]) {
    await userEvent.keyboard("{" + key + ">}{ArrowRight}{/" + key + "}");
    expect(stage).toHaveAccessibleName("first.png preview");
  }
  const menu = await findFastControl("button", "Download artifact");
  click(menu);
  await userEvent.keyboard("{ArrowRight}");
  expect(stage).toHaveAccessibleName("first.png preview");
  await userEvent.keyboard("{Escape}");
  click(await findFastControl("button", "Enter fullscreen"));
  await userEvent.keyboard("{ArrowRight}");
  expect(stage).toHaveAccessibleName("first.png preview");
  stage.focus();
  await userEvent.keyboard("{ArrowRight}");
  const side = await screen.findByRole("group", { name: "second.png preview" });
  side.focus();
  await userEvent.keyboard("{ArrowRight}");
  await screen.findByRole("group", { name: "third.png preview" });
  click(await findFastControl("button", "Exit fullscreen"));
  const third = await screen.findByRole("group", { name: "third.png preview" });
  third.focus();
  await userEvent.keyboard("{ArrowLeft}");
  await screen.findByRole("group", { name: "second.png preview" });
});

test("chat-image-navigation-shortcuts-002 an unreadable image explains the failure and lets the reader continue", async () => {
  vi.spyOn(HTMLImageElement.prototype, "decode").mockResolvedValue();
  const missing = attachment("second.png", "image/png");
  const cover = artifactFile("first.png", { contentType: "image/png" });
  const restricted = artifactFile(missing.filename, {
    id: missing.id,
    contentType: missing.contentType,
    url: "https://app.okou.ai" + missing.path,
  });
  const lastFile = artifactFile("third.png", { contentType: "image/png" });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Removed gallery image" },
    });
  });
  await openMessageFile(context, cover, {
    host: "app.okou.ai",
    relatedFiles: [restricted, lastFile],
  });
  (await screen.findByRole("group", { name: "first.png preview" })).focus();
  await userEvent.keyboard("{ArrowRight}");
  await screen.findByRole("heading", { name: "You can’t view this artifact" });
  await userEvent.keyboard("{ArrowRight}");
  const last = await screen.findByRole("group", { name: "third.png preview" });
  await waitFor(() => {
    const image = within(last).getByAltText("third.png");
    expect(image).toHaveAttribute("src", lastFile.url);
    expect(image).toBeVisible();
  });
});

test("chat-image-navigation-shortcuts-004 the sidebar keeps keyboard focus until the private image has decoded", async () => {
  const privateImage = attachment("map-detail.png", "image/png");
  const signed = "https://cdn.example.test/signed/sidebar-second.png";
  const lookup = context.mocks.deferred<void>();
  const releaseUrl = context.mocks.deferred<void>();
  const decoding = context.mocks.deferred<void>();
  const pixels = context.mocks.deferred<void>();
  context.mocks.api(
    artifactReferencesContract.resolve,
    async ({ params, withSignal, respond }) => {
      expect("/artifacts/" + params.reference).toBe(privateImage.path);
      if (!lookup.settled()) {
        lookup.resolve();
      }
      await withSignal(releaseUrl.promise);
      return respond(200, {
        url: signed,
        downloadUrl: signed,
        filename: privateImage.filename,
        contentType: privateImage.contentType,
        target: { kind: "file", id: privateImage.id },
        expiresAt: "2099-01-01T00:00:00Z",
      });
    },
  );
  vi.spyOn(HTMLImageElement.prototype, "decode").mockImplementation(function (
    this: HTMLImageElement,
  ) {
    if (this.src === signed) {
      if (!decoding.settled()) {
        decoding.resolve();
      }
      return pixels.promise;
    }
    return Promise.resolve();
  });
  const cover = artifactFile("map-cover.png", { contentType: "image/png" });
  const detail = artifactFile("map-detail.png", {
    id: privateImage.id,
    contentType: "image/png",
    url: "https://app.okou.ai" + privateImage.path,
  });
  await openMessageFile(context, cover, {
    host: "app.okou.ai",
    relatedFiles: [detail],
  });
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const first = await within(sidebar).findByRole("group", {
    name: "map-cover.png preview",
  });
  await waitFor(() => {
    expect(within(first).getByAltText(cover.filename)).toBeVisible();
  });
  first.focus();
  await userEvent.keyboard("{ArrowRight}");
  await waitFor(() => {
    expect(lookup.settled()).toBeTruthy();
  });
  const second = await within(sidebar).findByRole("group", {
    name: "map-detail.png preview",
  });
  expect(second).toHaveFocus();
  const pendingImage = within(second).queryByAltText<HTMLImageElement>(
    detail.filename,
  );
  expect([undefined, cover.url]).toContain(pendingImage?.src);
  releaseUrl.resolve();
  await waitFor(() => {
    expect(decoding.settled()).toBeTruthy();
  });
  await waitFor(() => {
    const image = within(second).getByAltText(detail.filename);
    expect(image).toHaveAttribute("src", signed);
    expect(image).not.toBeVisible();
  });
  expect(second).toHaveFocus();
  pixels.resolve();
  await waitFor(() => {
    expect(within(second).getByAltText(detail.filename)).toBeVisible();
  });
  expect(second).toHaveFocus();
});

const STORAGE = "https://okou-uploads.example.r2.cloudflarestorage.com";

/** A presigned R2 object whose stored key no longer carries the filename. */
function signedObject(key: string, disposition?: string): string {
  const url = new URL(`${STORAGE}/uploads/${key}`);
  if (disposition) {
    url.searchParams.set("response-content-disposition", disposition);
  }
  url.searchParams.set("X-Amz-Expires", "3600");
  url.searchParams.set("X-Amz-Signature", `signature-${key}`);
  return url.href;
}

const HEIC_SOURCE = signedObject("7f3c91d2a4");

const HEIC_DOWNLOAD = signedObject(
  "7f3c91d2a4",
  'attachment; filename="photo.HEIC"',
);

const JPEG_SOURCE = signedObject("c25e8b0f16");

function serveSignedFiles(): void {
  const files = new Map([
    ["file-photo-heic", { url: HEIC_SOURCE, downloadUrl: HEIC_DOWNLOAD }],
    [
      "file-harbor-jpeg",
      {
        url: JPEG_SOURCE,
        downloadUrl: signedObject(
          "c25e8b0f16",
          'attachment; filename="harbor.jpg"',
        ),
      },
    ],
  ]);
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const file = files.get(query.file_id);
    if (!file) {
      return respond(404, {
        error: { code: "FILE_NOT_FOUND", message: "File not found" },
      });
    }
    return respond(200, {
      ...file,
      expiresAt: "2099-01-01T00:00:00.000Z",
      publicUrl: null,
    });
  });
}

/** A full-resolution converted rendition of the signed original. */
function expectConvertedOriginal(image: HTMLElement): void {
  const src = image.getAttribute("src") ?? "";
  const match = /^https:\/\/cdn\.vm7\.io\/cdn-cgi\/image\/([^/]+)\/(.+)$/u.exec(
    src,
  );
  expect(match?.[2]).toBe(HEIC_SOURCE);
  expect(match?.[1]).toContain("format=auto");
  expect(match?.[1]).not.toMatch(/(?:^|,)(?:width|height)=/u);
}

test("an iPhone photo opens at full resolution and downloads its original (image/heic, sidebar first=false)", async () => {
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "user",
        content: "Which photo should go on the cover?",
        createdAt: "2026-03-10T00:00:00Z",
        fileParts: [
          {
            type: "file",
            fileId: "file-photo-heic",
            filenameSnapshot: "photo.HEIC",
            contentType: "image/heic",
          },
          {
            type: "file",
            fileId: "file-harbor-jpeg",
            filenameSnapshot: "harbor.jpg",
            contentType: "image/jpeg",
          },
        ],
      },
    ],
  });
  serveSignedFiles();
  const browser = context.mocks.browser.blobDownload();
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });

  click(await findNamedLink("Preview photo.HEIC"));
  const lightbox = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expectConvertedOriginal(
      within(lightbox).getByTestId("artifact-sidebar-body-image"),
    );
  });

  click(await findNamedButton("2 / 2 · harbor.jpg", lightbox));
  await waitFor(() => {
    expect(
      within(lightbox).getByTestId("artifact-sidebar-body-image"),
    ).toHaveAttribute("src", JPEG_SOURCE);
  });
  click(await findNamedButton("1 / 2 · photo.HEIC", lightbox));
  await waitFor(() => {
    expectConvertedOriginal(
      within(lightbox).getByTestId("artifact-sidebar-body-image"),
    );
  });

  const sidebar = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expectConvertedOriginal(
      within(sidebar).getByTestId("artifact-sidebar-body-image"),
    );
  });
  click(await findNamedButton("Download artifact", sidebar));
  click(await findNamedMenuItem("Download"));

  await waitFor(() => {
    expect(
      browser.downloads.map(({ url, filename }) => {
        return { url, filename };
      }),
    ).toStrictEqual([{ url: HEIC_DOWNLOAD, filename: "photo.HEIC" }]);
  });
});

test("an inaccessible HEIC artifact keeps its access error in the image viewer", async () => {
  const reference = artifactReferencePath(
    "a7000000-0000-4000-a000-000000000c51",
    "photo.HEIC",
  );
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "assistant",
        content: `Here is the [iPhone photo](${reference}) from the shoot.`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "heic-reference-event",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
  });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(403, {
      error: { code: "FORBIDDEN", message: "Artifact access denied" },
    });
  });
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });

  click(await findNamedLink("iPhone photo"));

  const viewer = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(viewer).findByRole("heading", {
      name: "You can’t view this artifact",
    }),
  ).resolves.toBeInTheDocument();
});

const { installCapabilityChat } = createChatCapabilityHelpers(context);

const ORIGINAL =
  "https://cdn.vm7.io/artifacts/tests/chat-attachments/photo.BMP";

test("assistant BMP images display the original in the thread and lightbox", async () => {
  installCapabilityChat({
    events: completedConversation(
      `Here is the scan you asked for.\n\n![photo.BMP](${ORIGINAL})`,
    ),
  });

  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });

  const inline = await waitFor(() => {
    const image = document.querySelector<HTMLImageElement>(
      `[data-role='assistant'] img[alt="photo.BMP"]`,
    );
    expect(image).toHaveAttribute("src", ORIGINAL);
    return image as HTMLImageElement;
  });

  click(inline.closest("a, button") ?? inline);

  const lightbox = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(
      within(lightbox).getByRole("img", { name: "photo.BMP" }),
    ).toHaveAttribute("src", ORIGINAL);
  });
});

test("inline artifact images navigate within a folded assistant run while external images open in a new tab", async () => {
  const first = artifactFile("step-one.png", { contentType: "image/png" });
  const second = artifactFile("step-two.png", { contentType: "image/png" });
  const externalImage = "https://outside.example.org/banner.png";
  const externalLink = "https://outside.example.org/diagram.png";
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "assistant",
        content: "Preparing the screenshots...",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "folded-progress-1",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
      {
        role: "assistant",
        content: "Still rendering...",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "folded-progress-2",
        sequenceNumber: 2,
        createdAt: "2026-03-10T00:00:02Z",
      },
      {
        role: "assistant",
        content: [
          `![first shot](${first.url})`,
          `![second shot](${second.url})`,
          `![external banner](${externalImage})`,
          `[Remote diagram](${externalLink})`,
        ].join("\n\n"),
        runId: ATTACHMENT_RUN_ID,
        runEventId: "folded-final-3",
        sequenceNumber: 3,
        createdAt: "2026-03-10T00:00:03Z",
      },
    ],
  });
  mockMessageArtifactDetails(context, () => {
    return [first, second];
  });

  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });

  const externalImg = await waitFor(() => {
    const img = document.querySelector<HTMLImageElement>(
      `[data-role="assistant"] img[alt="external banner"]`,
    );
    expect(img).toBeInTheDocument();
    return img!;
  });
  const externalAnchor = externalImg.closest("a");
  expect(externalAnchor).toHaveAttribute("href", externalImage);
  expect(externalAnchor).toHaveAttribute("target", "_blank");
  expect(externalAnchor?.getAttribute("rel")?.split(" ")).toStrictEqual(
    expect.arrayContaining(["noopener", "noreferrer"]),
  );

  const remoteLink = await findNamedLink("Remote diagram");
  expect(remoteLink).toHaveAttribute("href", externalLink);
  expect(remoteLink).toHaveAttribute("target", "_blank");
  expect(remoteLink.getAttribute("rel")?.split(" ")).toStrictEqual(
    expect.arrayContaining(["noopener", "noreferrer"]),
  );

  // Clicking external images or image links must not open the artifact sidebar.
  const preventNative = (event: MouseEvent) => {
    event.preventDefault();
  };
  externalAnchor!.addEventListener("click", preventNative);
  remoteLink.addEventListener("click", preventNative);
  click(externalAnchor!);
  click(remoteLink);
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();

  const firstInline = await waitFor(() => {
    const img = document.querySelector<HTMLImageElement>(
      `[data-role="assistant"] img[alt="first shot"]`,
    );
    expect(img).toBeInTheDocument();
    return img!;
  });
  click(firstInline.closest("a, button") ?? firstInline);

  const sidebar = await screen.findByTestId("artifact-sidebar");
  const firstPreview = await within(sidebar).findByRole("group", {
    name: "step-one.png preview",
  });
  await expect(
    findNamedButton("1 / 2 · step-one.png", sidebar),
  ).resolves.toHaveAttribute("aria-pressed", "true");
  expect(getNamedButton("2 / 2 · step-two.png", sidebar)).toBeEnabled();

  firstPreview.focus();
  await userEvent.keyboard("{ArrowRight}");
  const secondPreview = await within(sidebar).findByRole("group", {
    name: "step-two.png preview",
  });
  expect(secondPreview).toBeVisible();
  expect(getNamedButton("2 / 2 · step-two.png", sidebar)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  expect(getNamedButton("1 / 2 · step-one.png", sidebar)).toBeEnabled();

  await userEvent.keyboard("{ArrowLeft}");
  await expect(
    within(sidebar).findByRole("group", { name: "step-one.png preview" }),
  ).resolves.toBeVisible();
});
