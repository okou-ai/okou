import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { captureDownloadFailure } from "./hosted-download-grant-boundaries.ts";
import { now } from "../../../lib/time.ts";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import {
  findNamedMenuItem,
  ATTACHMENT_THREAD_ID,
  SECOND_ATTACHMENT_THREAD_ID,
  mockMessageArtifactDetails,
  mockAttachmentChat,
  mockSplitAttachmentChats,
  artifactFile,
} from "./chat-attachment-test-helpers.ts";
import { createHash } from "node:crypto";
import { test, expect } from "vitest";
import {
  act,
  screen,
  within,
  waitFor,
  fireEvent,
} from "@testing-library/react";
import { HttpResponse } from "msw";
import { unzipSync, strFromU8 } from "fflate";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { click, setupPage, startPage } from "../../../__tests__/page-helper.ts";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";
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
  serveReference,
  serveUploaded,
  uploadedArtifact,
  listedSite,
} from "./attachment-preview-boundaries.ts";
const context = testContext();
const site = "https://launch-site.okou.app/";
function publicSite() {
  context.mocks.api(hostContract.sitePreview, ({ respond }) => {
    return respond(200, { url: site, expiresAt: null });
  });
  return listedSite(context, site, "Expedition brief");
}
async function openSite() {
  const artifact = publicSite();
  await conversation(context, {
    chatEvents: [assistantRow("[Open expedition](" + site + ")")],
    artifacts: [artifact],
  });
  click(await findAction("link", "Open expedition"));
  return screen.findByTestId("artifact-sidebar");
}
test("A website without an artifact ID stays in the dialog and leaves the URL alone", async () => {
  context.mocks.api(hostContract.sitePreview, ({ respond }) => {
    return respond(200, { url: site, expiresAt: null });
  });
  await conversation(context, {
    chatEvents: [assistantRow("[Public expedition](" + site + ")")],
  });
  const before = location.href;
  click(await findAction("link", "Public expedition"));
  const dialog = await screen.findByTestId("attachment-lightbox-panel");
  await waitFor(() => {
    expect(dialog.querySelector("iframe")).toHaveAttribute("src", site);
  });
  expect(location.href).toBe(before);
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
});

test("Closing an unavailable file opened by ID returns to the Library without loading a transcript", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });
  mockMessageArtifactDetails(context, () => {
    return [];
  });
  let reads = 0;
  context.mocks.api(chatThreadEventsContract.rows, ({ respond }) => {
    reads++;
    return respond(404, {
      error: { code: "THREAD_NOT_FOUND", message: "Unknown chat" },
    });
  });
  const params = new URLSearchParams({
    pnl_type: "attachment",
    pnl_threadId: ATTACHMENT_THREAD_ID,
    pnl_attachmentId: "file:" + crypto.randomUUID(),
  });
  await setupPage({ context, path: "/artifacts?" + params.toString() });
  const panel = await screen.findByTestId(
    "thread-sidebar-artifact-unavailable",
  );
  expect(panel).toHaveTextContent("This artifact is no longer available.");
  click(await findAction("button", "Close artifact", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(location.pathname).toBe("/artifacts");
  expect(
    new URLSearchParams(location.search).has("pnl_attachmentId"),
  ).toBeFalsy();
  expect(reads).toBe(0);
});

test("a reference over Artifacts resolves the private document independently of any chat", async () => {
  const file = attachment("station-notes.txt", "text/plain");
  serveReference(context, file);
  mockMessageArtifactDetails(context, () => {
    return [
      artifactFile(file.filename, {
        url: file.path,
        contentType: file.contentType,
      }),
    ];
  });
  context.mocks.http.get(file.url.split("?")[0], () => {
    return HttpResponse.text("Station ready");
  });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });
  const params = new URLSearchParams({
    pnl_type: "attachment",
    pnl_threadId: ATTACHMENT_THREAD_ID,
    pnl_attachmentId: "ref:" + file.path.slice("/artifacts/".length),
  });
  await setupPage({ context, path: "/artifacts?" + params.toString() });
  const preview = await screen.findByTestId("artifact-sidebar");
  await within(preview).findByText("Station ready");
  expect(location.search).not.toContain("revision");
  click(await findAction("button", "Close artifact", preview));
  expect(location.pathname + location.search).toBe("/artifacts");
});

test("chat-attachment-artifact-viewer-001 reopening the private text requests a new grant for the same upload", async () => {
  const f = attachment("notes.txt", "text/plain");
  const renewal = "https://cdn.okou.io/artifacts/review/session/renewed.txt";
  let next = f.url;
  context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
    return respond(200, {
      url: next,
      downloadUrl: next,
      publicUrl: null,
      expiresAt: "2099-01-01T00:00:00.000Z",
    });
  });
  context.mocks.http.get(f.url.split("?")[0], () => {
    return HttpResponse.text("Original field notes");
  });
  context.mocks.http.get(renewal, () => {
    return HttpResponse.text("Renewed content");
  });
  await conversation(context, { chatEvents: [userRow(fileParts([f]))] });
  const open = await findAction("button", "Open text preview for notes.txt");
  click(open);
  const dialog = await screen.findByTestId("artifact-sidebar");
  await within(dialog).findByText("Original field notes");
  next = renewal;
  click(await findAction("button", "Close artifact", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  click(open);
  const again = await screen.findByTestId("artifact-sidebar");
  await within(again).findByText("Renewed content");
});

test("closing an unavailable attachment lets the same chat retry it", async () => {
  const file = attachment("retry.txt", "text/plain");
  serveUploaded(context, [file]);
  context.mocks.http.get(file.url.split("?")[0], () => {
    return HttpResponse.text("Recovered notes");
  });
  mockAttachmentChat(context, { chatEvents: [userRow(fileParts([file]))] });
  let available = false;
  mockMessageArtifactDetails(context, () => {
    return available ? [uploadedArtifact(file)] : [];
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });
  const open = await findAction("button", "Open text preview for retry.txt");
  click(open);
  const unavailable = await screen.findByTestId(
    "thread-sidebar-artifact-unavailable",
  );
  expect(unavailable).toHaveTextContent(
    "This artifact is no longer available.",
  );
  click(await findAction("button", "Close artifact", unavailable));
  await waitFor(() => {
    expect(unavailable).not.toBeInTheDocument();
  });
  available = true;
  click(open);
  const preview = await screen.findByTestId("artifact-sidebar");
  await within(preview).findByText("Recovered notes");
});

test("a late attachment failure cannot replace a newer preview in the same chat", async () => {
  const slow = attachment("earlier.txt", "text/plain");
  const next = attachment("later.txt", "text/plain");
  serveUploaded(context, [slow, next]);
  context.mocks.http.get(next.url.split("?")[0], () => {
    return HttpResponse.text("Latest notes");
  });
  mockAttachmentChat(context, {
    chatEvents: [userRow(fileParts([slow, next]))],
  });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const returned = context.mocks.deferred<void>();
  mockMessageArtifactDetails(context, async (url) => {
    if (url.includes(slow.id)) {
      started.resolve();
      await release.promise;
      returned.resolve();
      return [];
    }
    return [uploadedArtifact(next)];
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });
  const earlier = await findAction(
    "button",
    "Open text preview for earlier.txt",
  );
  const later = await findAction("button", "Open text preview for later.txt");
  click(earlier);
  await started.promise;
  const share = await findAction("button", "Share artifact");
  expect(share).toBeVisible();
  expect(share).toBeDisabled();
  await expect(
    findAction("link", "Open in a new window"),
  ).resolves.toHaveAttribute(
    "href",
    "/artifacts/" + slow.id.replaceAll("-", ""),
  );
  click(await findAction("button", "Enter fullscreen"));
  await expect(findAction("button", "Exit fullscreen")).resolves.toBeVisible();
  click(later);
  const preview = await screen.findByTestId("artifact-sidebar");
  await within(preview).findByText("Latest notes");
  expect(queryAction("button", "Share artifact", preview)).toBeNull();
  await act(async () => {
    release.resolve();
    await returned.promise;
  });
  expect(screen.getByTestId("artifact-sidebar")).toHaveTextContent(
    "Latest notes",
  );
  expect(
    screen.queryByTestId("thread-sidebar-artifact-unavailable"),
  ).toBeNull();
});

test("a free workspace can download a ZIP uploaded in chat", async () => {
  const bundle = attachment("field-notes.zip", "application/zip");
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      tier: "limited-free-1",
      ...billingPlanCapabilities("limited-free-1"),
      onboardingPaymentPending: false,
    });
  });
  serveUploaded(context, [bundle]);
  await conversation(context, { chatEvents: [userRow(fileParts([bundle]))] });

  await expect(
    findAction("link", "Download field-notes.zip"),
  ).resolves.toHaveAttribute(
    "href",
    "https://api.okou.ai/api/web/file-download?file_id=" + bundle.id,
  );
});

test("chat-attachment-artifact-viewer-028 unsupported file and ZIP cards download directly while Office cards open the sidebar", async () => {
  const bundle = attachment("release-bundle.zip", "application/zip");
  const deck = attachment("keynote-deck.key", "application/octet-stream");
  const proposal = attachment(
    "proposal.docx",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  );
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      const file = [bundle, deck, proposal].find((candidate) => {
        return candidate.path === "/artifacts/" + params.reference;
      });
      if (!file) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Missing reference" },
        });
      }
      return respond(200, {
        artifactId: file.id,
        url: file.url,
        downloadUrl: file.url,
        filename: file.filename,
        contentType: file.contentType,
        expiresAt: "2099-01-01T00:00:00.000Z",
        target: { kind: "file", id: file.id },
      });
    },
  );
  mockAttachmentChat(context, {
    chatEvents: [
      assistantRow(
        [
          `![${bundle.filename}](${bundle.path})`,
          `![${deck.filename}](${deck.path})`,
          `![${proposal.filename}](${proposal.path})`,
        ].join("\n\n"),
      ),
    ],
    artifacts: [bundle, deck, proposal].map((file) => {
      return artifactFile(file.filename, {
        id: file.id,
        url: file.path,
        contentType: file.contentType,
      });
    }),
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });

  for (const file of [bundle, deck]) {
    await expect(
      findAction("link", "Download " + file.filename),
    ).resolves.toHaveAttribute("href", attachmentHref(file));
  }
  click(await findAction("button", "Preview " + proposal.filename));
  const panel = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    return expect(
      new URL(panel.querySelector("iframe")!.src).searchParams.get("src"),
    ).toBe(proposal.url);
  });
});
function attachmentHref(file: ReturnType<typeof attachment>) {
  return (
    "https://api.okou.ai/api/artifact-references/" +
    file.path.split("/").at(-1) +
    "/attachment"
  );
}

test("a background tab starts its authorized download before the stylesheet is ready", async () => {
  const file = attachment("cross-origin.zip", "application/zip");
  const browser = context.mocks.browser.blobDownload();
  context.mocks.api(
    artifactDownloadsContract.download,
    ({ params, respond }) => {
      if ("/artifacts/" + params.reference !== file.path) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown artifact" },
        });
      }
      return respond(200, {
        kind: "file",
        filename: file.filename,
        url: file.url,
        contentType: file.contentType,
      });
    },
  );
  const styles = context.mocks.deferred<"loaded">();
  const previous = window.__mainStylesheetLoaded;
  window.__mainStylesheetLoaded = styles.promise;
  try {
    const startup = await startPage({
      context,
      host: "app.okou.ai",
      path: file.path.replace("/artifacts/", "/downloads/artifact/"),
    });
    try {
      await waitFor(() => {
        expect(browser.downloads).toStrictEqual([
          { url: file.url, filename: file.filename, blob: null },
        ]);
      });
    } finally {
      styles.resolve("loaded");
      await startup.ready;
    }
  } finally {
    if (previous === undefined) {
      delete window.__mainStylesheetLoaded;
    } else {
      window.__mainStylesheetLoaded = previous;
    }
  }
});

test("chat-attachment-artifact-viewer-029 inline ZIP links download directly without opening the sidebar", async () => {
  const bundle = attachment("field-pack.zip", "application/zip");
  serveReference(context, bundle);
  mockAttachmentChat(context, {
    chatEvents: [assistantRow("[Field pack](" + bundle.path + ")")],
    artifacts: [
      artifactFile(bundle.filename, {
        id: bundle.id,
        url: bundle.path,
        contentType: bundle.contentType,
      }),
    ],
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });
  const link = await findAction("link", "Field pack");
  expect(link).toHaveAttribute("href", attachmentHref(bundle));
  expect(fireEvent.click(link, { metaKey: true })).toBeTruthy();
  expect(fireEvent.click(link)).toBeTruthy();
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
});
test("chat-attachment-artifact-viewer-002 reselecting the hosted site and then audio reuses the sidebar", async () => {
  const f = attachment("debrief.mp3", "audio/mpeg");
  serveUploaded(context, [f]);
  const hosted = publicSite();
  await conversation(context, {
    chatEvents: [
      userRow(fileParts([f])),
      assistantRow("[Expedition](" + site + ")"),
    ],
    artifacts: [hosted],
  });
  const link = await findAction("link", "Expedition");
  click(link);
  const side = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    return expect(side.querySelector("iframe")?.src).toContain(site);
  });
  click(link);
  expect(screen.getAllByTestId("artifact-sidebar")).toHaveLength(1);
  expect(
    screen.getByTestId("artifact-sidebar").querySelector("iframe")?.src,
  ).toContain(site);
  expect(screen.queryByTestId("attachment-lightbox")).toBeNull();
  click(await findAction("button", "Open audio preview for debrief.mp3"));
  await waitFor(() => {
    const current = screen.getByTestId("artifact-sidebar");
    expect(current.querySelector("audio")).toHaveAttribute("src", f.url);
    expect(current.querySelector("iframe")).toBeNull();
  });
  expect(screen.queryByTestId("attachment-lightbox")).toBeNull();
});
test("chat-attachment-artifact-viewer-026 the sidebar player takes the video's own frame ratio once its metadata loads", async () => {
  const f = attachment("walkthrough.mp4", "video/mp4");
  serveReference(context, f);
  await conversation(context, {
    chatEvents: [assistantRow("[Walkthrough](" + f.path + ")")],
    artifacts: [
      artifactFile(f.filename, { url: f.path, contentType: f.contentType }),
    ],
  });
  click(await findAction("link", "Walkthrough"));
  const side = await screen.findByTestId("artifact-sidebar");
  const player = await within(side).findByLabelText(
    "Video preview for walkthrough.mp4",
  );
  Object.defineProperties(player, {
    videoWidth: { configurable: true, value: 1440 },
    videoHeight: { configurable: true, value: 900 },
  });
  fireEvent(player, new Event("loadedmetadata"));
  expect(player.style.getPropertyValue("--artifact-video-aspect-ratio")).toBe(
    "1440 / 900",
  );
});
test("chat-attachment-artifact-viewer-003 the public site's preview shows its title and publication date", async () => {
  const dialog = await openSite();
  async function header(surface: HTMLElement) {
    const title = await findAction("link", "Expedition brief", surface);
    expect(title).toHaveAttribute("href", site);
    expect(title).toHaveAttribute("target", "_blank");
    await expect(
      within(surface).findByText(/Updated at/),
    ).resolves.toBeVisible();
    expect(surface).not.toHaveTextContent(
      /launch-site\.html|Hosted site|[\d.]+\s*(?:KB|KiB|bytes)/,
    );
  }
  await header(dialog);
  expect(screen.queryByTestId("attachment-lightbox")).toBeNull();
});
test("chat-attachment-artifact-viewer-004 private site metadata shows an unlinked filename and update time", async () => {
  const f = attachment("private-site.html", "text/html");
  serveReference(context, f);
  await conversation(context, {
    chatEvents: [assistantRow("[Private publication](" + f.path + ")")],
    artifacts: [
      artifactFile(f.filename, {
        url: f.path,
        artifactKind: "hosted-site",
        contentType: f.contentType,
      }),
    ],
  });
  click(await findAction("link", "Private publication"));
  const dialog = await screen.findByTestId("artifact-sidebar");
  const name = await within(dialog).findByText(f.filename);
  expect(name.closest("a")).toBeNull();
  await expect(
    within(dialog).findByText(/Hosted site.*Updated at/),
  ).resolves.toBeVisible();
});
test("chat-attachment-artifact-viewer-006 each open chat navigates only its own private image sequence", async () => {
  const left = [
    attachment("shared.png", "image/png"),
    attachment("left-second.png", "image/png"),
  ];
  const right = [
    attachment("shared.png", "image/png"),
    attachment("right-second.png", "image/png"),
  ];
  left[0].url += "&pane=left";
  right[0].url += "&pane=right";
  serveUploaded(context, [...left, ...right]);
  mockSplitAttachmentChats(
    context,
    {
      threadId: ATTACHMENT_THREAD_ID,
      title: "Summit left",
      events: [
        {
          ...userRow([
            ...fileParts(left),
            { type: "text", text: "West route" },
          ]),
          id: crypto.randomUUID(),
        },
      ],
    },
    {
      threadId: SECOND_ATTACHMENT_THREAD_ID,
      title: "Summit right",
      events: [
        {
          ...userRow([
            ...fileParts(right),
            { type: "text", text: "East route" },
          ]),
          id: crypto.randomUUID(),
        },
      ],
    },
  );
  await setupPage({
    context,
    path:
      "/chats/" +
      ATTACHMENT_THREAD_ID +
      "?pnl_type=chat&pnl_threadId=" +
      SECOND_ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });
  async function next(text: string, files: typeof left) {
    const row = (await screen.findByText(text)).closest('[data-role="user"]')!;
    click(await findAction("link", "Preview shared.png", row));
    const dialog = await screen.findByTestId("artifact-sidebar");
    await waitFor(() => {
      return expect(dialog.querySelector("img")).toHaveAttribute(
        "src",
        files[0].url,
      );
    });
    click(await findAction("button", "2 / 2 · " + files[1].filename, dialog));
    await waitFor(() => {
      return expect(dialog.querySelector("img")).toHaveAttribute(
        "src",
        files[1].url,
      );
    });
    return dialog;
  }
  const east = await next("East route", right);
  click(await findAction("button", "Close artifact", east));
  await waitFor(() => {
    return expect(east).not.toBeInTheDocument();
  });
  const west = await next("West route", left);
  expect(west).toBeVisible();
  const side = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    return expect(
      within(side).getByTestId("artifact-sidebar-body-image"),
    ).toHaveAttribute("src", left[1].url);
  });
  click(await findAction("button", "1 / 2 · " + left[0].filename, side));
  await waitFor(() => {
    return expect(
      within(side).getByTestId("artifact-sidebar-body-image"),
    ).toHaveAttribute("src", left[0].url);
  });
});
test("chat-attachment-artifact-viewer-007 only the agent image offers a share action that copies its URL", async () => {
  const files = [
    attachment("camp.png", "image/png"),
    attachment("crew.png", "image/png"),
  ];
  serveUploaded(context, files);
  const url = "https://cdn.okou.io/artifacts/field/run/overview.png";
  const clipboard = context.mocks.browser.clipboardWriteText();
  await conversation(context, {
    chatEvents: [
      userRow(fileParts(files)),
      assistantRow("![Overview](" + url + ")"),
    ],
    artifacts: [
      artifactFile("overview.png", { url, contentType: "image/png" }),
    ],
  });
  for (const f of files) {
    click(await findAction("link", "Preview " + f.filename));
    const dialog = await screen.findByTestId("artifact-sidebar");
    await waitFor(() => {
      return expect(dialog.querySelector("img")).toHaveAttribute("src", f.url);
    });
    await expect(
      findAction("button", "Download artifact", dialog),
    ).resolves.toBeEnabled();
    expect(queryAction("button", "Share artifact", dialog)).toBeNull();
    click(await findAction("button", "Close artifact", dialog));
    await waitFor(() => {
      return expect(dialog).not.toBeInTheDocument();
    });
  }
  click(await screen.findByAltText("Overview"));
  const agent = await screen.findByTestId("artifact-sidebar");
  click(await findAction("button", "Share artifact", agent));
  await waitFor(() => {
    return expect(clipboard.writes).toContain(url);
  });
});
test("chat-attachment-artifact-viewer-008 the private site card uses its resolved screenshot when its detail request fails", async () => {
  const f = attachment("basecamp.html", "text/html");
  f.url = "https://pv-field.okou.app/";
  const cover = "https://cdn.okou.io/artifacts/field/run/basecamp.png";
  serveReference(context, f, cover);
  mockAttachmentChat(context, {
    chatEvents: [assistantRow("![Basecamp](" + f.path + ")")],
  });
  context.mocks.api(artifactReferencesContract.byUrl, ({ respond }) => {
    return respond(500, {
      error: {
        code: "INTERNAL_SERVER_ERROR",
        message: "Inventory unavailable",
      },
    });
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });
  const photo = await waitFor(() => {
    const img = Array.from(document.querySelectorAll("img")).find((i) => {
      return i.src.includes("basecamp.png");
    });
    if (!img) {
      throw new Error("Missing site cover");
    }
    return img;
  });
  fireEvent.load(photo);
  const card = photo.closest("a,button")!;
  expect(card.querySelector("iframe")).toBeNull();
  click(card);
  const dialog = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    return expect(dialog.querySelector("iframe")?.src).toContain(f.url);
  });
});
test.each([
  ["chat-attachment-artifact-viewer-013", "restricted.png", 404],
  ["chat-attachment-artifact-viewer-014", "restricted.pdf", 403],
  ["chat-attachment-artifact-viewer-015", "restricted.txt", 401],
] as const)(
  "%s explains a denied reference inside its lightbox",
  async (_id, name, status) => {
    const f = attachment(name, "application/octet-stream");
    context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
      return respond(status, {
        error: { code: "DENIED", message: "Access refused" },
      });
    });
    await conversation(context, {
      chatEvents: [assistantRow("[" + name + "](" + f.path + ")")],
    });
    click(await findAction("link", name));
    const dialog = await screen.findByTestId("artifact-sidebar");
    await expect(
      within(dialog).findByText(
        /may not exist.*different account or organization/,
      ),
    ).resolves.toBeVisible();
    await expect(
      within(dialog).findByText(
        /Ask the person who shared this link to check access/,
      ),
    ).resolves.toBeVisible();
    await expect(
      findAction("button", "Switch account", dialog),
    ).resolves.toBeEnabled();
  },
);
async function downloadSite() {
  const dialog = await openSite();
  click(await findAction("button", "Download artifact", dialog));
  click(await findNamedMenuItem("Download"));
}
function publication(
  contents: Record<string, string>,
  deploymentId: string = crypto.randomUUID(),
) {
  const downloadUrl = new URL(`/.okou/download/${"a".repeat(48)}`, site);
  const members = Object.entries(contents).map(([path, body]) => {
    return {
      path,
      size: new TextEncoder().encode(body).length,
      sha256: createHash("sha256").update(body).digest("hex"),
      contentType: path.endsWith(".css") ? "text/css" : "text/html",
      downloadUrl: `${downloadUrl.href}?${new URLSearchParams({ path })}`,
    };
  });
  for (const [path, body] of Object.entries(contents)) {
    context.mocks.http.get(new URL(path, site).href, () => {
      return HttpResponse.text(body);
    });
  }
  context.mocks.http.get(downloadUrl.href, ({ request }) => {
    const path = new URL(request.url).searchParams.get("path");
    const body = path ? contents[path] : undefined;
    return body === undefined
      ? new HttpResponse(null, { status: 404 })
      : HttpResponse.text(body);
  });
  return {
    siteId: crypto.randomUUID(),
    deploymentId,
    publicSlug: "launch-site",
    url: site,
    manifestHash: "a".repeat(64),
    downloadExpiresAt: new Date(now() + 300_000).toISOString(),
    fileCount: members.length,
    size: members.reduce((sum, file) => {
      return sum + file.size;
    }, 0),
    files: members,
  };
}
test("chat-attachment-artifact-viewer-023 the ZIP preserves both published paths and their content", async () => {
  const files = {
    "/index.html": '<link rel="stylesheet" href="/assets/field.css">',
    "/assets/field.css": "body { color: teal; }",
  };
  const manifest = publication(files);
  context.mocks.api(hostContract.files, ({ respond }) => {
    return respond(200, manifest);
  });
  const browser = context.mocks.browser.blobDownload();
  await downloadSite();
  await waitFor(() => {
    return expect(
      browser.downloads.map((d) => {
        return d.filename;
      }),
    ).toStrictEqual(["launch-site.zip"]);
  });
  const archive = unzipSync(
    new Uint8Array(await browser.downloads[0].blob!.arrayBuffer()),
  );
  expect(
    Object.fromEntries(
      Object.entries(archive).map(([path, bytes]) => {
        return ["/" + path, strFromU8(bytes)];
      }),
    ),
  ).toStrictEqual(files);
});
test("chat-attachment-artifact-viewer-024 a failed publication listing reports failure before producing any file", async () => {
  context.mocks.api(hostContract.files, ({ respond }) => {
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Listing unavailable" },
    });
  });
  const browser = context.mocks.browser.blobDownload();
  const sentry = captureDownloadFailure(context);
  await downloadSite();
  await expect(
    screen.findByText("Download failed"),
  ).resolves.toBeInTheDocument();
  expect(browser.downloads).toStrictEqual([]);
  expect(sentry.reports).toContainEqual(
    expect.objectContaining({
      type: "message",
      message: "Hosted publication download failed",
    }),
  );
});
test("chat-attachment-artifact-viewer-025 a single-page publication downloads the original page directly", async () => {
  const listed = context.mocks.deferred<void>();
  const page = attachment("launch-site.html", "text/html");
  page.url = site;
  serveReference(context, page);
  const manifest = publication(
    { "/index.html": "<!doctype html><h1>Launch overview</h1>" },
    page.id,
  );
  context.mocks.api(artifactDownloadsContract.files, ({ params, respond }) => {
    if ("/artifacts/" + params.reference !== page.path) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Unknown publication" },
      });
    }
    listed.resolve();
    return respond(200, manifest);
  });
  const browser = context.mocks.browser.blobDownload();
  await conversation(context, {
    chatEvents: [assistantRow("[Launch publication](" + page.path + ")")],
    artifacts: [
      artifactFile(page.filename, {
        id: page.id,
        url: page.path,
        contentType: page.contentType,
        artifactKind: "hosted-site",
      }),
    ],
  });
  click(await findAction("link", "Launch publication"));
  const dialog = await screen.findByTestId("artifact-sidebar");
  await within(dialog).findByText(/Hosted site.*Updated at/);
  click(await findAction("button", "Download artifact", dialog));
  click(await findNamedMenuItem("Download"));
  await listed.promise;
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe("launch-site.html");
  });
  await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(
    "<!doctype html><h1>Launch overview</h1>",
  );
});
