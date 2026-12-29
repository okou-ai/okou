import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { sharedThreadVisibilityContract } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import {
  sharedThreadsContract,
  type SharedMessage,
} from "@okouai/api-contracts/contracts/shared-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import {
  okouMessageAvatarAnimated,
  okouMessageAvatarAnimatedAvif,
  okouMessageAvatarStill,
  platformOkouWordmarkLightImg,
} from "../../../lib/static-assets.ts";
import {
  testContext,
  warmMermaidParser,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  getNamedButton,
  queryNamedButton,
} from "../../okou-page/__tests__/chat-attachment-test-helpers.ts";
import { findFastControl } from "../../okou-page/__tests__/chat-message-experience-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { entryHtml } from "../../okou-page/__tests__/hosted-download-boundaries.ts";
import { serveGrantedPublication } from "../../okou-page/__tests__/hosted-download-grant-boundaries.ts";
import previewStyles from "../../shared-artifact-page/__tests__/artifact-preview-fixture.css?inline";
import {
  promptFiles,
  publicConversation,
  sharedBody,
  sharedFile,
} from "./shared-preview-boundaries.ts";
import {
  SHARED_THREAD_ID,
  getLinkByName,
  setupSharedThreadPage,
  sharedThread,
} from "./shared-thread-test-helpers.ts";

const context = testContext();
warmMermaidParser();

const host = "app.okou.ai";
const media = "https://cdn.okou.io/fieldwork";

const readingPath = "/share/threads/" + SHARED_THREAD_ID;
const readingUrl = "https://app.okou.ai" + readingPath;
const question = "Which receipts are still outstanding?";
const responses = [
  "November statement",
  "**December:** documents received",
  "Keep the signed copy.",
] as const;

const lightboxSite = sharedFile("lightsite1.html", "text/html", "#slide-4");
const lightboxMovie = sharedFile("lightvid01.mp4", "video/mp4", "#t=34");

function readMessage(message: SharedMessage) {
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(200, sharedThread({ messages: [message] }));
  });
  return setupSharedThreadPage(context, { host: "app.okou.ai" });
}

function attachment(filename: string, contentType: string) {
  return { filename, contentType, size: 1200, url: `${media}/${filename}` };
}

function expectThumbnail(
  image: HTMLElement,
  source: string,
  width: number,
  height: number,
) {
  const original = new URL(source);
  const thumbnail = new URL(image.getAttribute("src") ?? "", location.href);
  const [options, ...file] = thumbnail.pathname
    .slice("/cdn-cgi/image/".length)
    .split("/");
  const dimensions = new URLSearchParams(options?.replaceAll(",", "&"));
  expect(thumbnail.origin + "/" + file.join("/")).toBe(original.href);
  expect(dimensions.get("width")).toBe(String(width));
  expect(dimensions.get("height")).toBe(String(height));
}

function expectNewTab(link: HTMLElement, url: string) {
  expect(link).toHaveAttribute("href", url);
  expect(link).toHaveAttribute("target", "_blank");
  expect(link.getAttribute("rel")?.split(/\s+/u)).toStrictEqual(
    expect.arrayContaining(["noopener", "noreferrer"]),
  );
}

function snapshot(extension: string, fragment = "") {
  return `https://${host}/artifacts/coastal023.${extension}${fragment}`;
}

function bytes(extension: string) {
  return `https://media.example.test/archive/coast.${extension}?grant=temporary`;
}

function conversation(messages: SharedMessage[]) {
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(200, sharedThread({ title: "Coastal survey", messages }));
  });
}

async function visitSharedThread(signedIn = false, missing = false) {
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return missing
      ? respond(404, {
          error: { code: "NOT_FOUND", message: "Missing shared conversation" },
        })
      : respond(
          200,
          sharedThread({
            title: "Receipts review",
            messages: [
              { role: "user", messageIndex: 0, content: question },
              ...responses.map((content, i) => {
                return {
                  role: "assistant" as const,
                  messageIndex: i + 1,
                  content,
                  runIndex: 1,
                };
              }),
            ],
          }),
        );
  });
  await setupPage({
    context,
    path: readingPath,
    host: "app.okou.ai",
    auth: signedIn ? undefined : null,
  });
}

async function openShareDialog() {
  click(await findFastControl("button", "Share"));
  return screen.findByRole("dialog");
}

function findPublicLightbox() {
  return screen.findByTestId("public-artifact-lightbox");
}

async function expectLightboxMedia(
  panel: HTMLElement,
  tag: string,
  url: string,
) {
  await waitFor(() => {
    return expect(panel.querySelector(tag)).toHaveAttribute("src", url);
  });
}

async function pressLightboxButton(panel: HTMLElement, name: string) {
  click(await findAction("button", name, panel));
}

async function loadCardCover(card: HTMLElement, url: string) {
  const image = await waitFor(() => {
    const img = card.querySelector("img");
    expect(img?.src).toContain(url);
    return img!;
  });
  fireEvent.load(image);
}

test("shared-thread-attachments-001 reads an image thumbnail and the accompanying PDF as original-file links", async () => {
  const image = attachment("station.png", "image/png");
  const pdf = attachment("readings.pdf", "application/pdf");
  await readMessage({
    role: "user",
    messageIndex: 0,
    content: "Station readings",
    attachments: [image, pdf],
  });
  const thumbnail = await screen.findByAltText(image.filename);
  const photo = screen.getByLabelText(image.filename, { selector: "a" });
  expect(photo).toContainElement(thumbnail);
  expectThumbnail(thumbnail, image.url, 480, 320);
  expectNewTab(photo, image.url);
  expectNewTab(screen.getByLabelText(pdf.filename, { selector: "a" }), pdf.url);
});

test("shared-thread-attachments-002 shows the loaded inline thumbnail with the full-size image as its destination", async () => {
  const url = media + "/cross-section.png";
  await readMessage({
    role: "assistant",
    messageIndex: 1,
    content: `![Cross section](${url})`,
  });
  const picture = await screen.findByAltText("Cross section");
  expectThumbnail(picture, url, 400, 360);
  fireEvent.load(picture);
  await waitFor(() => {
    return expect(
      screen.queryByTestId("markdown-image-preview-loading"),
    ).not.toBeInTheDocument();
  });
  expect(picture).toBeVisible();
  expect(picture.closest("a")).toHaveAttribute("href", url);
});

test("shared-thread-attachments-004 presents an attachment-only SVG prompt as a file link", async () => {
  const drawing = attachment("profile.svg", "image/svg+xml");
  await readMessage({
    role: "user",
    messageIndex: 0,
    content: "",
    attachments: [drawing],
  });
  const link = await screen.findByLabelText(drawing.filename, {
    selector: "a",
  });
  expect(within(link).getByText(drawing.filename)).toBeInTheDocument();
  expectNewTab(link, drawing.url);
  expect(link.querySelector("img")).toBeNull();
  expect(screen.queryByAltText(drawing.filename)).not.toBeInTheDocument();
});

test("shared-thread-private-artifacts-001 opens snapshot media while preserving the author's linked message", async () => {
  const mime = new Map([
    ["png", "image/png"],
    ["html", "text/html"],
    ["mp4", "video/mp4"],
    ["mp3", "audio/mpeg"],
    ["pdf", "application/pdf"],
  ]);
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      const [reference, extension = ""] = params.reference.split(".");
      const contentType = mime.get(extension);
      if (reference !== "coastal023" || !contentType) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown format" },
        });
      }
      return respond(200, {
        url: bytes(extension),
        downloadUrl: bytes(extension) + "&attachment=1",
        filename: "coast." + extension,
        contentType,
        expiresAt: "2099-01-01T00:00:00Z",
        target: {
          kind: extension === "html" ? "html" : "file",
          id: "40000000-0000-4000-9000-000000000023",
        },
        sharedThreadSnapshot: true,
      });
    },
  );
  const content = [
    `![Tide line](${snapshot("png", "#detail")})`,
    `![Survey slides](${snapshot("html", "#slide-3")})`,
    `![Field video](${snapshot("mp4")})`,
    `![Field recording](${snapshot("mp3")})`,
    `![Survey report](${snapshot("pdf", "#page=2")})`,
    `[Download image](${snapshot("png", "#detail")})`,
  ].join("\n\n");
  conversation([{ role: "assistant", messageIndex: 0, content }]);
  const clipboard = context.mocks.browser.clipboardWriteText();
  await setupSharedThreadPage(context, { host });
  const image = await screen.findByAltText("Tide line");
  expect(image).toHaveAttribute("src", bytes("png") + "#detail");
  expect(image.closest("a")).toHaveAttribute(
    "href",
    snapshot("png", "#detail"),
  );
  const slides = await screen.findByTitle("Survey slides preview");
  expect(slides).toHaveAttribute("src", bytes("html") + "#slide-3");
  expect(slides.closest("a")).toHaveAttribute(
    "href",
    snapshot("html", "#slide-3"),
  );
  expect(getLinkByName("Download image")).toHaveAttribute(
    "href",
    snapshot("png", "#detail"),
  );
  const film = await screen.findByLabelText("Preview Field video");
  await waitFor(() => {
    expect(film.querySelector("video")).toHaveAttribute(
      "src",
      bytes("mp4") + "#t=0.001",
    );
  });
  for (const [label, ext, fragment, selector] of [
    ["Field recording", "mp3", "", "audio"],
    ["Survey report", "pdf", "#page=2", "iframe"],
  ] as const) {
    const cardTitle = screen.getByText(label);
    expect(cardTitle.closest("a")).toHaveAttribute(
      "href",
      snapshot(ext, fragment),
    );
    click(cardTitle);
    const dialog = await screen.findByRole("dialog", { name: label });
    await waitFor(() => {
      expect(dialog.querySelector(selector)).toHaveAttribute(
        "src",
        bytes(ext) + fragment,
      );
    });
    click(within(dialog).getByLabelText("Close"));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
  }
  click(screen.getByLabelText("Copy message"));
  await waitFor(() => {
    expect(clipboard.writes).toContain(content);
  });
});

test("shared-thread-private-artifacts-003 renders three denied resources without embedding their reference URLs", async () => {
  const html = snapshot("html", "#slide-3");
  const photo = snapshot("png", "#detail");
  const attachment = snapshot("jpeg");
  conversation([
    {
      role: "user",
      messageIndex: 0,
      content: "Survey evidence",
      attachments: [
        {
          filename: "survey-mark.jpeg",
          contentType: "image/jpeg",
          size: 1024,
          url: attachment,
        },
      ],
    },
    {
      role: "assistant",
      messageIndex: 1,
      content: `![Tide line](${photo})\n\n![Survey slides](${html})`,
    },
  ]);
  const denials = [photo, html, attachment].map((url) => {
    return {
      reference: new URL(url).pathname.split("/").pop(),
      response: context.mocks.deferred<void>(),
    };
  });
  context.mocks.api(
    artifactReferencesContract.resolve,
    async ({ params, respond }) => {
      const denial = denials.find(({ reference }) => {
        return reference === params.reference;
      });
      if (!denial) {
        throw new Error("Unexpected shared reference: " + params.reference);
      }
      await denial.response.promise;
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Snapshot access denied" },
      });
    },
  );
  await setupSharedThreadPage(context, { host });
  for (const [index, denial] of denials.entries()) {
    denial.response.resolve();
    await waitFor(() => {
      const unavailable = screen.getAllByRole("status").filter((element) => {
        return (
          element.textContent?.trim() === "You can’t view this artifact" ||
          element.getAttribute("aria-label") === "You can’t view this artifact"
        );
      });
      expect(unavailable).toHaveLength(index + 1);
    });
  }
  expect(screen.queryByAltText("Tide line")).not.toBeInTheDocument();
  expect(screen.queryByAltText("survey-mark.jpeg")).not.toBeInTheDocument();
  expect(screen.queryByTitle("Survey slides preview")).not.toBeInTheDocument();
  expect(document.querySelector("iframe")).toBeNull();
  expect(getLinkByName("survey-mark.jpeg")).toHaveAttribute("href", attachment);
  expect(document.querySelector(`a[href="${html}"]`)).toBeInTheDocument();
  for (const stable of [photo, html, attachment]) {
    expect(document.querySelector(`[src="${stable}"]`)).toBeNull();
  }
});

test("shared-thread-diagrams-001 downloads the displayed SVG from the conversation viewer", async () => {
  const browser = context.mocks.browser.blobDownload();
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(
      200,
      sharedThread({
        messages: [
          {
            role: "assistant",
            messageIndex: 0,
            content:
              "Survey sequence\n\n```mermaid\nflowchart LR\nStart --> Finish\n```",
          },
        ],
      }),
    );
  });
  await setupSharedThreadPage(context);
  await expect(screen.findByAltText("Diagram")).resolves.toBeInTheDocument();
  click(getNamedButton("View diagram"));
  const viewer = await screen.findByRole("dialog");
  const preview = await within(viewer).findByRole("img", {
    name: "diagram.svg",
  });
  const imageUrl = preview.getAttribute("src");
  if (!imageUrl) {
    throw new Error("Missing rendered diagram URL");
  }
  const svg = browser.blobForUrl(imageUrl);
  expect(svg?.type).toBe("image/svg+xml");
  for (const name of [
    "Close",
    "Enter fullscreen",
    "Zoom in",
    "Zoom out",
    "Reset zoom",
  ]) {
    expect(getNamedButton(name, viewer)).toBeEnabled();
  }
  for (const name of ["Share", "Copy link", "Open in split view"]) {
    expect(queryNamedButton(name, viewer)).toBeNull();
  }

  click(getNamedButton("Download", viewer));
  await waitFor(() => {
    return expect(browser.downloads).toContainEqual({
      url: imageUrl,
      filename: "diagram.svg",
      blob: svg,
    });
  });
  const saved = browser.downloads[0]?.blob;
  if (!saved) {
    throw new Error("Download contained no SVG data");
  }
  const drawing = new DOMParser().parseFromString(
    await saved.text(),
    "image/svg+xml",
  );
  expect(drawing.documentElement.localName).toBe("svg");
});

test("shared-thread-presentation-001 lets the signed-out reader return to a missing conversation after sign-in", async () => {
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Unknown share" },
    });
  });
  await setupSharedThreadPage(context, { host });
  await expect(
    screen.findByText("You can’t view this chat"),
  ).resolves.toBeInTheDocument();
  const header = screen.getByRole("banner");
  expect(getLinkByName("Okou", header)).toHaveAttribute(
    "href",
    "https://app.okou.ai",
  );
  const back = new URL("https://app.okou.ai/sign-in");
  back.searchParams.set("redirect_url", location.href);
  expect(getLinkByName("Sign in", header)).toHaveAttribute("href", back.href);
  const recovery = screen.getByRole("main");
  expect(getLinkByName("Sign in", recovery)).toHaveAttribute("href", back.href);
  back.pathname = "/sign-up";
  expect(getLinkByName("Sign up", header)).toHaveAttribute("href", back.href);
});

test("a signed-in reader keeps the shared conversation URL across workspaces", async () => {
  await visitSharedThread(true, true);
  const address = location.href;
  click(await findFastControl("button", "Switch account"));
  await waitFor(() => {
    expect(mockedClerk.openSignIn).toHaveBeenCalledWith(
      expect.objectContaining({ forceRedirectUrl: address }),
    );
  });
  const reload = vi.spyOn(window.location, "reload");
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(
      { id: "recipient", fullName: "Jamie Chen" },
      { id: "new", token: "new-token" },
    );
    clerk.organization({
      activeOrg: { id: "recipient-org", name: "Editorial" },
    });
    clerk.stateChanged();
  });
  expect(reload).toHaveBeenCalledOnce();
  expect(location.href).toBe(address);
});

test("shared-thread-presentation-002 reads the published heading hierarchy and emphasis in dark mode", async () => {
  context.mocks.browser.matchMedia((q) => {
    return q === "(prefers-color-scheme: dark)";
  });
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(
      200,
      sharedThread({
        title: "Public launch plan",
        messages: [
          {
            role: "user",
            messageIndex: 0,
            content: "Which phase ships first?",
          },
          {
            role: "assistant",
            messageIndex: 1,
            content:
              "# Primary\n\n## Secondary\n\nStart with the **public preview**.",
          },
        ],
      }),
    );
  });
  await setupSharedThreadPage(context, { host });
  await expect(
    screen.findByRole("heading", { level: 2, name: "Secondary" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByRole("heading", { level: 1, name: "Primary" }),
  ).toBeInTheDocument();
  expect(
    screen.getByText("public preview", { selector: "strong" }),
  ).toBeInTheDocument();
  expect(screen.getByText("Which phase ships first?")).toBeInTheDocument();
  const header = screen.getByRole("banner");
  expect(within(header).getByText("Public launch plan")).toBeInTheDocument();
  const home = getLinkByName("Okou", header);
  expect(home).toHaveAttribute("href", "https://app.okou.ai");
  expect(home.querySelector("img")).toHaveAttribute(
    "src",
    platformOkouWordmarkLightImg,
  );
  expect(screen.queryByTestId("rich-content-loading")).not.toBeInTheDocument();
});

test("shared-thread-presentation-005 keeps literal prompt emphasis beside a safe external link", async () => {
  const url = "https://example.com/report";
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(
      200,
      sharedThread({
        messages: [
          {
            role: "user",
            messageIndex: 0,
            content: `Compare ${url} with **bold** notes.`,
          },
        ],
      }),
    );
  });
  await setupSharedThreadPage(context, { host });
  const urlText = await screen.findByText(url, { selector: "a" });
  expect(urlText.parentElement).toBeVisible();
  expect(urlText.parentElement).toHaveTextContent(
    `Compare ${url} with **bold** notes.`,
  );
  expect(urlText).toHaveAttribute("href", url);
  expect(urlText).toHaveAttribute("target", "_blank");
  expect(urlText.getAttribute("rel")?.split(/\s+/u)).toStrictEqual(
    expect.arrayContaining(["noopener", "noreferrer"]),
  );
});

test.each([false, true])(
  "only the newest shared reply offers motion (name line: %s)",
  async (nameLine) => {
    context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
      return respond(
        200,
        sharedThread({
          messages: [
            {
              role: "assistant",
              messageIndex: 0,
              content: "First reply",
              runIndex: 0,
            },
            {
              role: "assistant",
              messageIndex: 1,
              content: "Latest reply",
              runIndex: 1,
            },
            { role: "user", messageIndex: 2, content: "One more question" },
          ],
        }),
      );
    });
    await setupPage({
      context,
      path: "/share/threads/" + SHARED_THREAD_ID,
      host,
      featureSwitches: {
        [FeatureSwitchKey.OkouAnimatedAvatar]: true,
        [FeatureSwitchKey.ChatReplyNameLine]: nameLine,
      },
    });
    const first = (await screen.findByText("First reply")).closest(
      '[data-role="assistant"]',
    );
    const latest = (await screen.findByText("Latest reply")).closest(
      '[data-role="assistant"]',
    );
    await waitFor(() => {
      const sources = latest?.querySelectorAll(
        'source[media="(prefers-reduced-motion: no-preference)"]',
      );
      expect(sources).toHaveLength(2);
      expect(sources?.[0]).toHaveAttribute("type", "image/avif");
      expect(sources?.[0]).toHaveAttribute(
        "srcset",
        okouMessageAvatarAnimatedAvif,
      );
      expect(sources?.[1]).toHaveAttribute("srcset", okouMessageAvatarAnimated);
    });
    expect(first?.querySelector("img")).toHaveAttribute(
      "src",
      okouMessageAvatarStill,
    );
    expect(first?.querySelector("picture")).toBeNull();
    expect(latest?.querySelector("img")).toHaveAttribute(
      "src",
      okouMessageAvatarStill,
    );
  },
);

test("shared-thread-actions-002 An unavailable conversation explains access and offers the visitor sign-in", async () => {
  await visitSharedThread(false, true);
  await screen.findByText("You can’t view this chat");
  expect(
    screen.getByText(/private or no longer available/i),
  ).toBeInTheDocument();
  await expect(findFastControl("link", "Sign in")).resolves.toHaveAttribute(
    "href",
    expect.stringContaining("/sign-in"),
  );
});

test("Signed-out readers can follow footnotes in shared replies", async () => {
  const reply = sharedBody(
    "Receipts[^date].\n\n[^date]: Received on December 8.",
  );
  await publicConversation(context, [], [reply]);
  click(await findFastControl("link", "1"));
  await waitFor(() => {
    expect(document.getElementById(location.hash.slice(1))).toHaveTextContent(
      "Received on December 8.",
    );
  });
});

test("shared-thread-actions-005 A visitor copies the question and the entire formatted answer in order", async () => {
  const clip = context.mocks.browser.clipboardWriteText();
  await visitSharedThread();
  const user = await screen.findByText(question);
  click(
    await findFastControl(
      "button",
      "Copy message",
      user.closest('[data-role="user"]')!,
    ),
  );
  await waitFor(() => {
    return expect(clip.writes.at(-1)).toBe(question);
  });
  await screen.findByText("Copied!");
  const answer = await screen.findByText(responses[2]!);
  click(
    await findFastControl(
      "button",
      "Copy message",
      answer.closest('[data-role="assistant"]')!,
    ),
  );
  await waitFor(() => {
    return expect(clip.writes).toStrictEqual([
      question,
      responses.join("\n\n"),
    ]);
  });
});

test("shared-thread-actions-006 The public share dialog confirms copying the current conversation URL", async () => {
  const clip = context.mocks.browser.clipboardWriteText();
  await visitSharedThread();
  const dialog = await openShareDialog();
  click(await findFastControl("button", "Copy link", dialog));
  await findFastControl("button", "Copied", dialog);
  expect(clip.writes.at(-1)).toBe(readingUrl);
});

test("shared-thread-actions-009 A signed-in recipient can copy the share link without owner controls", async () => {
  const clip = context.mocks.browser.clipboardWriteText();
  context.mocks.api(sharedThreadVisibilityContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Recipient has no owner settings" },
    });
  });
  await visitSharedThread(true);
  const dialog = await openShareDialog();
  click(await findFastControl("button", "Copy link", dialog));
  await findFastControl("button", "Copied", dialog);
  expect(clip.writes.at(-1)).toBe(readingUrl);
  expect(within(dialog).queryByRole("radiogroup")).toBeNull();
});

test("shared-thread-actions-007 Workspace ownership stays visible while the creator changes access twice", async () => {
  const clip = context.mocks.browser.clipboardWriteText();
  const oldRevision = crypto.randomUUID(),
    org = { id: "org_123", name: "Receipts team" };
  let current = {
    id: SHARED_THREAD_ID,
    audience: "organization" as "organization" | "private" | "public",
    revision: oldRevision,
    organization: org,
  };
  const writing = context.mocks.deferred<void>(),
    save = context.mocks.deferred<void>(),
    reading = context.mocks.deferred<void>(),
    refresh = context.mocks.deferred<void>();
  context.mocks.api(sharedThreadVisibilityContract.get, async ({ respond }) => {
    if (current.audience === "private") {
      reading.resolve();
      await refresh.promise;
    }
    return respond(200, current);
  });
  context.mocks.api(
    sharedThreadVisibilityContract.update,
    async ({ body, respond }) => {
      if (body.audience === "private") {
        writing.resolve();
        await save.promise;
      }
      current = {
        ...current,
        audience: body.audience,
        revision: crypto.randomUUID(),
      };
      return respond(200, current);
    },
  );
  await visitSharedThread(true);
  const dialog = await openShareDialog();
  const w = within(dialog);
  const orgOption = await findFastControl("radio", /Receipts team/, dialog);
  expect(orgOption).toHaveAttribute("aria-checked", "true");
  click(await findFastControl("button", "Copy link", dialog));
  await waitFor(() => {
    return expect(clip.writes.at(-1)).toBe(readingUrl);
  });
  const priv = await findFastControl("radio", /Only me/, dialog),
    pub = await findFastControl("radio", /Anyone with the link/, dialog);
  click(priv);
  await writing.promise;
  const group = w.getByRole("radiogroup");
  expect(group).toHaveAttribute("aria-busy", "true");
  for (const option of [priv, pub, orgOption]) {
    expect(option).toBeEnabled();
    expect(option).toHaveAttribute("aria-checked", "false");
  }
  click(pub);
  save.resolve();
  await reading.promise;
  expect(orgOption).toBeInTheDocument();
  expect(group).toHaveAttribute("aria-busy", "true");
  expect(w.queryByText(/loading permissions/i)).toBeNull();
  refresh.resolve();
  await waitFor(() => {
    return expect(pub).toHaveAttribute("aria-checked", "true");
  });
  expect(group).not.toHaveAttribute("aria-busy", "true");
});

test("shared-thread-artifact-lightbox-001 a signed-out reader keeps the slide and copies the stable site link", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText(),
    browser = context.mocks.browser.blobDownload();
  serveGrantedPublication(context, { single: true });
  const { unauthenticated } = await publicConversation(
    context,
    [lightboxSite],
    [sharedBody("![Board report](" + lightboxSite.original + ")")],
  );
  const card = await screen.findByTestId("markdown-artifact-preview-html");
  await loadCardCover(card, lightboxSite.cover);
  expect(card).toHaveAttribute("href", lightboxSite.original);
  expect(card.querySelector("iframe")).toBeNull();
  click(card);
  const panel = await findPublicLightbox();
  await expectLightboxMedia(
    panel,
    "iframe",
    lightboxSite.url + lightboxSite.fragment,
  );
  const frame = panel.querySelector("iframe")!;
  expect(frame.sandbox.contains("allow-scripts")).toBeTruthy();
  expect(frame.sandbox.contains("allow-top-navigation")).toBeFalsy();
  expect(within(panel).queryByRole("radiogroup")).toBeNull();
  expect(queryAction("button", "More artifact actions", panel)).toBeNull();
  expect(queryAction("button", "Share", panel)).toBeNull();
  await pressLightboxButton(panel, "Copy link");
  await waitFor(() => {
    return expect(clipboard.writes).toContain(lightboxSite.original);
  });
  await pressLightboxButton(panel, "Download");
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe(lightboxSite.name);
  });
  await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(entryHtml);
  await expectLightboxMedia(
    panel,
    "iframe",
    lightboxSite.url + lightboxSite.fragment,
  );
  await pressLightboxButton(panel, "Enter fullscreen");
  await pressLightboxButton(panel, "Exit fullscreen");
  await pressLightboxButton(panel, "Close");
  await waitFor(() => {
    return expect(panel).not.toBeInTheDocument();
  });
  expect(card).toBeVisible();
  expect(unauthenticated).toContain("view:" + lightboxSite.name);
});

test("shared-thread-artifact-lightbox-003 a member downloads the public movie without losing its time fragment", async () => {
  const browser = context.mocks.browser.blobDownload();
  const { grants } = await publicConversation(
    context,
    [lightboxMovie],
    [promptFiles([lightboxMovie])],
    true,
  );
  click(await findAction("button", "Preview " + lightboxMovie.name));
  const panel = await findPublicLightbox();
  await expectLightboxMedia(
    panel,
    "video",
    lightboxMovie.url + lightboxMovie.fragment,
  );
  const publicSave = lightboxMovie.url + "?public-save=member";
  grants.set(lightboxMovie.name, { ...lightboxMovie, download: publicSave });
  await pressLightboxButton(panel, "Download");
  await waitFor(() => {
    return expect(browser.downloads).toContainEqual({
      filename: lightboxMovie.name,
      url: publicSave,
      blob: null,
    });
  });
  await expectLightboxMedia(
    panel,
    "video",
    lightboxMovie.url + lightboxMovie.fragment,
  );
});

test("shared-thread-artifact-lightbox-010 separate prompt covers keep both original links through copying", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await publicConversation(
    context,
    [lightboxMovie, lightboxSite],
    [promptFiles([lightboxMovie, lightboxSite])],
  );
  const video = await findAction("button", "Preview " + lightboxMovie.name),
    web = await screen.findByTestId("markdown-artifact-preview-html");
  await loadCardCover(video, lightboxMovie.cover);
  await loadCardCover(web, lightboxSite.cover);
  for (const [card, f, tag] of [
    [video, lightboxMovie, "video"],
    [web, lightboxSite, "iframe"],
  ] as const) {
    click(card);
    const panel = await findPublicLightbox();
    await expectLightboxMedia(panel, tag, f.url + f.fragment);
    await pressLightboxButton(panel, "Copy link");
    await waitFor(() => {
      return expect(clipboard.writes).toContain(f.original);
    });
    await pressLightboxButton(panel, "Close");
    await waitFor(() => {
      return expect(panel).not.toBeInTheDocument();
    });
  }
  expect(clipboard.writes).toStrictEqual([
    lightboxMovie.original,
    lightboxSite.original,
  ]);
  await loadCardCover(video, lightboxMovie.cover);
  await loadCardCover(web, lightboxSite.cover);
});

test("shared-thread-artifact-lightbox-011 revocation leaves the shared conversation and its site open", async () => {
  const browser = context.mocks.browser.blobDownload();
  serveGrantedPublication(context, { single: true });
  const { grants } = await publicConversation(
    context,
    [lightboxSite],
    [promptFiles([lightboxSite])],
  );
  const locationBefore = location.href;
  click(await screen.findByTestId("markdown-artifact-preview-html"));
  const panel = await findPublicLightbox();
  await expectLightboxMedia(
    panel,
    "iframe",
    lightboxSite.url + lightboxSite.fragment,
  );
  grants.delete(lightboxSite.name);
  await pressLightboxButton(panel, "Download");
  const notice = "This attachment is currently unavailable.";
  await expect(within(panel).findByRole("alert")).resolves.toHaveTextContent(
    notice,
  );
  expect(screen.getAllByText(notice)).toHaveLength(1);
  expect(browser.downloads).toStrictEqual([]);
  expect(location.href).toBe(locationBefore);
  await expectLightboxMedia(
    panel,
    "iframe",
    lightboxSite.url + lightboxSite.fragment,
  );

  grants.set(lightboxSite.name, lightboxSite);
  await pressLightboxButton(panel, "Download");
  await waitFor(() => {
    expect(browser.downloads[0]?.filename).toBe(lightboxSite.name);
  });
  await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(entryHtml);
  expect(within(panel).queryByRole("alert")).not.toBeInTheDocument();
});

test("the shared preview keeps a download error in the dialog when the service fails", async () => {
  const browser = context.mocks.browser.blobDownload();
  await publicConversation(
    context,
    [lightboxSite],
    [promptFiles([lightboxSite])],
  );
  click(await screen.findByTestId("markdown-artifact-preview-html"));
  const panel = await findPublicLightbox();
  await expectLightboxMedia(
    panel,
    "iframe",
    lightboxSite.url + lightboxSite.fragment,
  );
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(500, {
      error: {
        code: "INTERNAL_SERVER_ERROR",
        message: "Reference lookup failed",
      },
    });
  });
  await pressLightboxButton(panel, "Download");
  await expect(within(panel).findByRole("alert")).resolves.toHaveTextContent(
    "Download failed",
  );
  expect(browser.downloads).toStrictEqual([]);
});

test("shared-thread-artifact-lightbox-012 a captioned image card retains its external destination and previews in the conversation", async () => {
  const image = sharedFile("survey0001.png", "image/png");
  await publicConversation(
    context,
    [image],
    [sharedBody("![Northern ridge](" + image.original + ")")],
  );
  const thumb = await screen.findByAltText("Northern ridge");
  await waitFor(() => {
    return expect(thumb.getAttribute("src")).toContain(
      new URL(image.url).pathname,
    );
  });
  const card = thumb.closest("a")!;
  expect(card).toHaveAttribute("href", image.original);
  expect(card).toHaveAttribute("target", "_blank");
  click(card);
  const panel = await findPublicLightbox();
  await expectLightboxMedia(panel, "img", image.url);
  await expect(
    within(panel).findByRole("heading", { name: "Northern ridge" }),
  ).resolves.toBeVisible();
});

test("shared-thread-artifact-lightbox-013 the document card and prose link each supply their own title", async () => {
  const doc = sharedFile("survey0002.pdf", "application/pdf");
  await publicConversation(
    context,
    [doc],
    [
      sharedBody(
        "![Field packet](" +
          doc.original +
          ")\n\n[Read the survey](" +
          doc.original +
          ")",
      ),
    ],
  );
  const card = await screen.findByTestId("markdown-artifact-preview-pdf");
  click(card);
  const panel = await findPublicLightbox();
  await waitFor(() => {
    return expect(panel.querySelector("iframe")?.src).toContain(doc.url);
  });
  expect(
    within(panel).getByRole("heading", { name: "Field packet" }),
  ).toBeVisible();
  await pressLightboxButton(panel, "Close");
  await waitFor(() => {
    return expect(panel).not.toBeInTheDocument();
  });
  click(await findAction("link", "Read the survey"));
  const reopened = await findPublicLightbox();
  await expect(
    within(reopened).findByRole("heading", { name: "Read the survey" }),
  ).resolves.toBeVisible();
  await waitFor(() => {
    return expect(reopened.querySelector("iframe")?.src).toContain(doc.url);
  });
});

test("shared-thread-artifact-lightbox-014 a prompt image opens its named viewer in this conversation", async () => {
  const f = sharedFile("survey0003.png", "image/png");
  await publicConversation(context, [f], [promptFiles([f])]);
  const before = location.href;
  const opened = context.mocks.browser.open();
  const link = await findAction("link", f.name);
  expect(fireEvent.click(link, { button: 0 })).toBeFalsy();
  const panel = await findPublicLightbox();
  await expectLightboxMedia(panel, "img", f.url);
  expect(within(panel).getByRole("heading", { name: f.name })).toBeVisible();
  expect(location.href).toBe(before);
  expect(opened.calls).toStrictEqual([]);
});

test("shared-thread-artifact-lightbox-015 Escape unwinds the diagram then fullscreen then the note", async () => {
  const f = sharedFile("survey0004.md", "text/markdown");
  context.mocks.http.get(f.url, () => {
    return HttpResponse.text(
      "# Field procedure\n\nTake a reading.\n\n```mermaid\nflowchart LR\nA-->B\n```",
    );
  });
  await publicConversation(
    context,
    [f],
    [sharedBody("[Survey notes](" + f.original + ")")],
  );
  click(await findAction("link", "Survey notes"));
  const panel = await findPublicLightbox();
  expect(
    within(panel).getByRole("heading", { name: "Survey notes" }),
  ).toBeVisible();
  await expect(
    within(panel).findByText("Take a reading."),
  ).resolves.toBeVisible();
  await pressLightboxButton(panel, "Enter fullscreen");
  const expand = await findAction("button", "View diagram", panel);
  click(expand);
  const layer = await screen.findByTestId("artifact-diagram-lightbox");
  await expect(within(layer).findByRole("img")).resolves.toBeVisible();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(layer).not.toBeInTheDocument();
  });
  await waitFor(() => {
    return expect(expand).toHaveFocus();
  });
  await expect(
    findAction("button", "Exit fullscreen", panel),
  ).resolves.toBeVisible();
  await userEvent.keyboard("{Escape}");
  await expect(
    findAction("button", "Enter fullscreen", panel),
  ).resolves.toBeVisible();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(panel).not.toBeInTheDocument();
  });
});

test.each([false, true])(
  "preview dialog PPTX fills edge-to-edge when fullBleedPresentationPreview enabled=%s",
  async (enabled) => {
    const styles = document.createElement("style");
    styles.textContent = previewStyles;
    document.head.append(styles);
    context.signal.addEventListener(
      "abort",
      () => {
        styles.remove();
      },
      { once: true },
    );
    context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
      return respond(200, {
        enabled: enabled ? [FeatureSwitchKey.FullBleedPresentationPreview] : [],
      });
    });
    const f = sharedFile(
      "briefing01.pptx",
      "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    );
    await publicConversation(
      context,
      [f],
      [sharedBody("[Quarterly deck](" + f.original + ")")],
      true,
    );
    click(await findAction("link", "Quarterly deck"));
    const panel = await findPublicLightbox();
    const frame = await within(panel).findByTitle("briefing01.pptx preview");
    const stage = within(panel).getByTestId("artifact-dialog-stage");
    const content = stage.firstElementChild;
    expect.assert(content);
    expect(content).toContainElement(frame);
    await waitFor(() => {
      expect(getComputedStyle(content).maxWidth).toBe(
        enabled ? "none" : "900px",
      );
      expect(getComputedStyle(stage).padding === "0px").toBe(enabled);
    });
  },
);
