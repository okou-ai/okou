import { createHash } from "node:crypto";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import {
  artifactCatalogContract,
  type ArtifactDetail,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  mockClerkSessionTransitioning,
  mockedClerk,
} from "../../../__tests__/mock-auth.ts";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  testContext,
  warmMermaidParser,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  artifact,
  getButtonByName,
  queryButtonByName,
} from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import {
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  artifactFile,
  findNamedButton,
  findNamedLink,
  findNamedMenuItem,
  getNamedButton,
  mockAttachmentChat,
  publicArtifactUrl,
  queryNamedButton,
} from "../../okou-page/__tests__/chat-attachment-test-helpers.ts";
import previewStyles from "./artifact-preview-fixture.css?inline";
import { fileArtifactDetail } from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
import {
  SHARED_THREAD_ID,
  sharedThread,
} from "../../shared-thread-page/__tests__/shared-thread-test-helpers.ts";

const context = testContext();
warmMermaidParser();

const ANONYMOUS_PATH = "/artifacts/shore023ab.png?source=mail#detail";
const ANONYMOUS_HOST = "app.okou.ai";
const ANONYMOUS_ADDRESS = `https://${ANONYMOUS_HOST}${ANONYMOUS_PATH}`;

const FAVORITE_CATALOG_ID = "a0000000-0000-4000-a000-000000000002";
const FAVORITE_FILE_ID = "b0000000-0000-4000-a000-000000000002";
const FAVORITE_PATH = "/artifacts/70000000000040008000000000000022.png";
const FAVORITE_FILENAME = "Shared survey.png";

const HTML_REPORT_REFERENCE = "htmlreport01.md";
const HTML_REPORT_URL = publicArtifactUrl("report.md");
const HTML_IMAGE_REFERENCE = "htmlimg001.png";
const HTML_IMAGE_URL =
  "https://media.example.test/private/report-image.png?signature=html-preview";
const HTML_IMAGE_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==";

const markdownImageDocReference = "whiteprd01.md";
const markdownImageReference = "layoutref1.png";
const markdownImageDocUrl = "https://media.example.test/whiteboard-prd.md";
const markdownImageUrl =
  "https://media.example.test/private/split-layout.png?signature=preview";
const markdownImageId = "70000000-0000-4000-8000-000000000023";
const markdownImageExternalUrl =
  "https://images.example.test/external-layout.png";

const deletionCatalogId = "30000000-0000-4000-9000-000000000023";
const deletionFileId = "40000000-0000-4000-9000-000000000023";
const deletionFilePath = "/artifacts/survey0023.png";
const deletionThreadPath = `/share/threads/${SHARED_THREAD_ID}`;
const deletionTitle = "Coastal survey";

const sharedPageFileId = "70000000-0000-4000-8000-000000000022";
const sharedPageFilename = "site-plan.png";
const sharedPagePath = "/artifacts/70000000000040008000000000000022.png";
const sharedPageDownloadUrl =
  "https://files.example.test/delivery/site-plan-attachment";
const sharedPageImageUrl = "https://files.example.test/preview/site-plan.png";

function mockFavoritePublicImage(snapshot = false) {
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(200, {
      url: "https://files.example.test/survey.png",
      downloadUrl: "https://files.example.test/survey-original.png",
      ...(snapshot ? { sharedThreadSnapshot: true } : {}),
      preview: { filename: FAVORITE_FILENAME, contentType: "image/png" },
    });
  });
}

function getFavoriteMenuItem(name: string, menu: HTMLElement): HTMLElement {
  const item = queryAllByRoleFast("menuitem", menu).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!item) {
    throw new Error(`Expected favorite action "${name}"`);
  }
  return item;
}

async function openMarkdownHtmlReport(
  source: string,
  options: {
    enabled?: boolean;
    signedOut?: boolean;
    imageAvailable?: boolean;
  } = {},
) {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled:
        options.enabled === false ? [] : [FeatureSwitchKey.MarkdownHtmlPreview],
    });
  });
  context.mocks.http.get(HTML_REPORT_URL, () => {
    return HttpResponse.text(source);
  });
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (params.reference === HTML_REPORT_REFERENCE) {
        return respond(200, {
          target: { kind: "file", id: "70000000-0000-4000-8000-000000000032" },
          filename: "report.md",
          contentType: "text/markdown",
          url: HTML_REPORT_URL,
          downloadUrl: HTML_REPORT_URL,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      if (
        params.reference === HTML_IMAGE_REFERENCE &&
        options.imageAvailable !== false
      ) {
        return respond(200, {
          target: { kind: "file", id: "70000000-0000-4000-8000-000000000033" },
          filename: "report-image.png",
          contentType: "image/png",
          url: HTML_IMAGE_URL,
          downloadUrl: HTML_IMAGE_URL,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Artifact unavailable" },
      });
    },
  );
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(200, {
      preview: { filename: "report.md", contentType: "text/markdown" },
      url: HTML_REPORT_URL,
      downloadUrl: HTML_REPORT_URL,
    });
  });
  await setupPage({
    context,
    path: `/artifacts/${HTML_REPORT_REFERENCE}`,
    host: "app.okou.ai",
    auth: options.signedOut ? null : undefined,
  });
  return within(await screen.findByRole("document"));
}

function mockMarkdownImageDocument(source: string, imageAvailable = true) {
  context.mocks.http.get(markdownImageDocUrl, () => {
    return HttpResponse.text(source);
  });
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (params.reference === markdownImageDocReference) {
        return respond(200, {
          target: { kind: "file", id: "70000000-0000-4000-8000-000000000022" },
          filename: "Whiteboard PRD.md",
          contentType: "text/markdown",
          url: markdownImageDocUrl,
          downloadUrl: markdownImageDocUrl,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      if (params.reference === markdownImageReference && imageAvailable) {
        return respond(200, {
          target: { kind: "file", id: markdownImageId },
          filename: "split-layout.png",
          contentType: "image/png",
          url: markdownImageUrl,
          downloadUrl: markdownImageUrl,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Artifact unavailable" },
      });
    },
  );
}

function deletionMissing() {
  return { error: { code: "NOT_FOUND", message: "Resource unavailable" } };
}

function serveDeletionImage() {
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      url: "https://media.example.test/survey.png",
      downloadUrl: "https://media.example.test/survey.download",
      filename: deletionTitle + ".png",
      contentType: "image/png",
      expiresAt: "2099-01-01T00:00:00Z",
      target: { kind: "file", id: deletionFileId },
    });
  });
}

function serveOwnedArtifact(kind: "file" | "thread") {
  const summary = artifact({ title: deletionTitle, id: deletionCatalogId });
  let detail: ArtifactDetail;
  if (kind === "file") {
    serveDeletionImage();
    context.mocks.api(
      artifactReferencesContract.ownerArtifact,
      ({ params, respond }) => {
        return params.reference === "survey0023.png"
          ? respond(200, { artifactId: deletionCatalogId })
          : respond(404, deletionMissing());
      },
    );
    detail = fileArtifactDetail(summary, {
      fileId: deletionFileId,
      filename: deletionTitle + ".png",
      contentType: "image/png",
      url: "https://media.example.test/survey.png",
    });
  } else {
    context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
      return respond(200, sharedThread({ title: deletionTitle }));
    });
    detail = {
      ...summary,
      kind: "shared-thread",
      sharedThreadId: SHARED_THREAD_ID,
      sharedThread: { id: SHARED_THREAD_ID },
    };
  }
  context.mocks.api(
    artifactCatalogContract.get,
    ({ params, query, respond }) => {
      const matches =
        kind === "file"
          ? params.artifactId === deletionCatalogId
          : params.artifactId === SHARED_THREAD_ID &&
            query.sourceKind === "shared-thread";
      return matches ? respond(200, detail) : respond(404, deletionMissing());
    },
  );
  const catalog = { deleted: false };
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: catalog.deleted ? [] : [detail],
      nextCursor: null,
    });
  });
  return catalog;
}

function openDeleteConfirmation() {
  return screen.findByRole("dialog", { name: `Delete ${deletionTitle}?` });
}

const deletionPages = [
  { kind: "file", id: "001", refresh: "006", path: deletionFilePath },
  { kind: "thread", id: "004", refresh: "007", path: deletionThreadPath },
] as const;

function fullscreenBrowser(enabled: boolean) {
  let active: Element | null = null;
  function show(element: Element | null) {
    active = element;
    document.dispatchEvent(new Event("fullscreenchange"));
    return Promise.resolve();
  }
  // Only the native Fullscreen API is simulated. React owns the page, dialog and focus.
  const properties: [object, string, PropertyDescriptor][] = [
    [document, "fullscreenEnabled", { value: enabled }],
    [
      document,
      "fullscreenElement",
      {
        get: () => {
          return active;
        },
      },
    ],
    [
      HTMLElement.prototype,
      "requestFullscreen",
      {
        value: function (this: HTMLElement) {
          return show(this);
        },
      },
    ],
    [
      document,
      "exitFullscreen",
      {
        value: () => {
          return show(null);
        },
      },
    ],
  ];
  for (const [target, key, descriptor] of properties) {
    const previous = Object.getOwnPropertyDescriptor(target, key);
    Object.defineProperty(target, key, { ...descriptor, configurable: true });
    context.signal.addEventListener(
      "abort",
      () => {
        if (previous) {
          Object.defineProperty(target, key, previous);
        } else {
          Reflect.deleteProperty(target, key);
        }
      },
      { once: true },
    );
  }
}

function openFullscreenArtifact(
  filename: string,
  contentType: string,
  url: string,
) {
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(200, {
      url,
      downloadUrl: url,
      preview: { filename, contentType },
    });
  });
  const extension = filename.split(".").pop();
  return setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: `/artifacts/field024ab.${extension}#west`,
  });
}

function missingReference() {
  return { error: { code: "NOT_FOUND", message: "Missing reference" } };
}

function mockSharedPageImageReference(
  reference = sharedPagePath.slice("/artifacts/".length),
  editorArtifactId?: string,
) {
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (params.reference !== reference) {
        return respond(404, missingReference());
      }
      return respond(200, {
        artifactId: sharedPageFileId,
        editorArtifactId,
        target: { kind: "file", id: sharedPageFileId },
        filename: sharedPageFilename,
        contentType: "image/png",
        url: sharedPageImageUrl,
        downloadUrl: sharedPageDownloadUrl,
        expiresAt: "2099-01-01T00:00:00Z",
      });
    },
  );
}

function unavailableReference() {
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(404, missingReference());
  });
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(404, missingReference());
  });
}

async function downloadSnapshotArtifact() {
  click(await findNamedButton("Download options"));
  click(await findNamedMenuItem("Download"));
}

test("anonymous-shared-artifact-page-001 shares the page address and saves the public image", async () => {
  const filename = "shoreline.png";
  const url = "https://media.example.test/maps/shoreline.png";
  const downloadUrl =
    "https://media.example.test/files/shoreline?disposition=attachment";
  context.mocks.api(
    artifactReferencesContract.publicUrl,
    ({ params, respond }) => {
      if (params.reference !== "shore023ab.png") {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "No such reference" },
        });
      }
      return respond(200, {
        url,
        downloadUrl,
        preview: { filename, contentType: "image/png" },
      });
    },
  );
  const clipboard = context.mocks.browser.clipboardWriteText();
  const browser = context.mocks.browser.blobDownload();
  await setupPage({
    context,
    host: ANONYMOUS_HOST,
    path: ANONYMOUS_PATH,
    auth: null,
  });
  await expect(
    screen.findByRole("img", { name: filename }),
  ).resolves.toHaveAttribute("src", url + "#detail");
  expect(screen.getByRole("heading", { name: filename })).toBeInTheDocument();
  expect(document.title).toBe(filename + " | Okou");
  click(await findNamedButton("Share"));
  await waitFor(() => {
    expect(clipboard.writes).toContain(ANONYMOUS_ADDRESS);
  });
  click(await findNamedButton("Download options"));
  click(await findNamedMenuItem("Download"));
  await waitFor(() => {
    expect(browser.downloads).toContainEqual({
      url: downloadUrl,
      filename,
      blob: null,
    });
  });
  expect(location.href).toBe(ANONYMOUS_ADDRESS);
  expect(screen.queryByTestId("app-sign-in")).not.toBeInTheDocument();
});

test("anonymous-shared-artifact-page-003 offers sign-in only after the unavailable page explains access", async () => {
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "No public reference" },
    });
  });
  const navigation = context.mocks.browser.locationAssign();
  await setupPage({
    context,
    host: ANONYMOUS_HOST,
    path: ANONYMOUS_PATH,
    auth: null,
  });
  await expect(
    screen.findByRole("heading", { name: "You can’t view this artifact" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByRole("heading", { name: "Artifacts" }),
  ).toBeInTheDocument();
  expect(
    screen.getByText(/It may be private or no longer available/u),
  ).toBeInTheDocument();
  expect(
    screen.queryByText(/shared with a different account/u),
  ).not.toBeInTheDocument();
  expect(screen.queryByTestId("artifact-dialog-stage")).not.toBeInTheDocument();
  expect(location.href).toBe(ANONYMOUS_ADDRESS);
  expect(screen.queryByTestId("app-sign-in")).not.toBeInTheDocument();
  expect(navigation.calls).toStrictEqual([]);
  click(await findNamedButton("Sign in"));
  await waitFor(() => {
    const target = new URL(navigation.calls[0] ?? "", ANONYMOUS_ADDRESS);
    expect(target.origin).toBe(location.origin);
    expect(target.pathname).toBe("/sign-in");
    expect(Object.fromEntries(target.searchParams)).toMatchObject({
      utm_source: "artifact",
      utm_medium: "referral",
      utm_campaign: "shared_access",
    });
    expect(
      new URLSearchParams(target.hash.split("?")[1]).get("redirect_url"),
    ).toBe(ANONYMOUS_ADDRESS);
  });
});

test("A signed-in shared-artifact reader favorites the catalog identity from the existing more menu", async () => {
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      target: { kind: "file", id: FAVORITE_FILE_ID },
      filename: FAVORITE_FILENAME,
      contentType: "image/png",
      url: "https://files.example.test/survey.png",
      downloadUrl: "https://files.example.test/survey-original.png",
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  context.mocks.api(artifactFavoritesContract.resolve, ({ query, respond }) => {
    expect(query.url).toBe(`https://app.okou.ai${FAVORITE_PATH}`);
    return respond(200, { artifactId: FAVORITE_CATALOG_ID, favorited: false });
  });
  context.mocks.api(artifactFavoritesContract.create, ({ body, respond }) => {
    expect(body).toStrictEqual({ artifactId: FAVORITE_CATALOG_ID });
    return respond(200, { artifactId: FAVORITE_CATALOG_ID, favorited: true });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: FAVORITE_PATH,
  });
  await expect(
    screen.findByRole("img", { name: FAVORITE_FILENAME }),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(getButtonByName("More artifact actions")).toBeEnabled();
  });
  click(getButtonByName("More artifact actions"));
  let menu = await screen.findByRole("menu");
  click(getFavoriteMenuItem("Add to favorites", menu));
  await expect(
    screen.findByText("Added to favorites"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(FAVORITE_PATH);
  click(getButtonByName("More artifact actions"));
  menu = await screen.findByRole("menu");
  expect(
    getFavoriteMenuItem("Remove from favorites", menu),
  ).toBeInTheDocument();
});

test.each([
  { signedIn: false, snapshot: false },
  { signedIn: true, snapshot: true },
])(
  "Public previews preserve access without favorite actions for signed-out visitors or nested snapshots: %j",
  async ({ signedIn, snapshot }) => {
    mockFavoritePublicImage(snapshot);
    if (signedIn) {
      context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Use the public snapshot" },
        });
      });
    }
    await setupPage({
      context,
      host: "app.okou.ai",
      path: FAVORITE_PATH,
      auth: signedIn ? undefined : null,
    });
    await expect(
      screen.findByRole("img", { name: FAVORITE_FILENAME }),
    ).resolves.toBeInTheDocument();
    expect(queryButtonByName("More artifact actions")).toBeUndefined();
    expect(getButtonByName("Share")).toBeEnabled();
  },
);

test("A shared conversation favorites the whole conversation from its header menu", async () => {
  const sharedPath = `/share/threads/${SHARED_THREAD_ID}`;
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(200, sharedThread({ title: "Shared launch review" }));
  });
  context.mocks.api(artifactFavoritesContract.resolve, ({ query, respond }) => {
    expect(query.url).toBe(`https://app.okou.ai${sharedPath}`);
    return respond(200, { artifactId: FAVORITE_CATALOG_ID, favorited: false });
  });
  context.mocks.api(artifactFavoritesContract.create, ({ body, respond }) => {
    expect(body).toStrictEqual({ artifactId: FAVORITE_CATALOG_ID });
    return respond(200, { artifactId: FAVORITE_CATALOG_ID, favorited: true });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: sharedPath,
  });
  await expect(
    screen.findByRole("heading", { name: "Shared launch review" }),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(getButtonByName("More artifact actions")).toBeEnabled();
  });
  click(getButtonByName("More artifact actions"));
  const menu = await screen.findByRole("menu");
  click(getFavoriteMenuItem("Add to favorites", menu));
  await expect(
    screen.findByText("Added to favorites"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(sharedPath);
});

test("Shared Markdown reports embed closed HTML blocks without changing ordinary code or surrounding prose", async () => {
  const document = await openMarkdownHtmlReport(
    [
      "# Revenue report",
      "",
      "Revenue increased.",
      "",
      "```html-preview",
      "<style>.metrics{display:grid;grid-template-columns:1fr 1fr}</style>",
      '<div class="metrics" style="display:grid;grid-template-columns:1fr 1fr"><p>Revenue ¥1.2m</p><svg viewBox="0 0 200 80"><defs><linearGradient id="growth"><stop stop-color="blue"/></linearGradient></defs><rect width="200" height="80" fill="url(#growth)"/><text x="10" y="40">Growth 24%</text></svg></div>',
      '<script>parent.reportExecuted = true</script><iframe src="https://example.test/"></iframe>',
      "```",
      "",
      "## Next steps",
      "",
      "```html",
      "<div>Example source</div>",
      "```",
    ].join("\n"),
  );
  const frame = await document.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    return expect(frame.srcdoc).toContain("Revenue ¥1.2m");
  });
  const embedded = new DOMParser().parseFromString(frame.srcdoc, "text/html");
  expect(embedded.querySelector("style")).toHaveTextContent("background:white");
  expect(embedded.querySelector("text")?.textContent).toBe("Growth 24%");
  expect(embedded.querySelector("linearGradient")).not.toBeNull();
  expect(embedded.querySelector(".metrics")?.getAttribute("style")).toContain(
    "grid-template-columns:1fr 1fr",
  );
  expect(frame).toHaveAttribute(
    "sandbox",
    "allow-scripts allow-popups allow-popups-to-escape-sandbox",
  );
  expect(embedded.querySelector("iframe")).toBeNull();
  expect(embedded.querySelectorAll("script")).toHaveLength(1);
  expect(frame.srcdoc).not.toContain("parent.reportExecuted");
  expect(
    document.getByRole("heading", { name: "Next steps" }),
  ).toBeInTheDocument();
  expect(document.getByText("Revenue increased.")).toBeInTheDocument();
  expect(
    frame
      .closest('[role="document"]')
      ?.querySelector("pre code")
      ?.textContent?.trim(),
  ).toBe("<div>Example source</div>");
});

test("Shared Markdown keeps embedded images and drops unsupported media sources", async () => {
  const image = "data:image/png;base64," + HTML_IMAGE_BASE64;
  const report = await openMarkdownHtmlReport(
    [
      `<img alt="Chart" src="${image}" srcset="/large.png 2x">`,
      '<img alt="Notes" src="data:text/plain,notes">',
    ].join("\n\n"),
  );
  const chart = await report.findByAltText("Chart");
  expect(chart).toHaveAttribute("src", image);
  expect(chart).not.toHaveAttribute("srcset");
  expect(report.getByAltText("Notes")).not.toHaveAttribute("src");
});

test("An incomplete HTML fence remains readable source in a truncated report", async () => {
  const document = await openMarkdownHtmlReport(
    "# In progress\n\n```html-preview\n<div>Partial section</div>",
  );
  await expect(
    document.findByText("<div>Partial section</div>"),
  ).resolves.toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("Authored raw HTML cannot forge a report preview slot", async () => {
  const document = await openMarkdownHtmlReport(
    '# Report\n\n<div data-okou-html-preview="authored">Ordinary content</div>',
  );
  await expect(
    document.findByText("Ordinary content"),
  ).resolves.toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("Percentage and custom-property heights render as HTML content", async () => {
  const source =
    '<section><style>html,body,main{height:100%}.track{height:32px}.bar{height:100%;width:60%}.metric{--metric-height:48px;height:var(--metric-height)}</style><div class="track"><div class="bar"></div></div><p class="metric">Signup 60%</p></section>';
  const document = await openMarkdownHtmlReport(
    `# Funnel\n\n\`\`\`html-preview\n${source}\n\`\`\``,
  );
  const frame = await document.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    return expect(frame.srcdoc).toContain("Signup 60%");
  });
  expect(frame.srcdoc).toContain(".bar{height:100%;width:60%}");
});

test.each([
  "height:100vh",
  ".card{height:100cqh}",
  ".card{height:200px}@media(min-height:150px){.card{height:50px}}",
  ".card{height:200px}@media(100px < height < 300px){.card{height:50px}}",
  ".card{height:200px}@media(orientation:landscape){.card{height:50px}}",
  ".card{height:200px}@media(min-aspect-ratio:1/1){.card{height:50px}}",
  String.raw`.card{height:200px}@media(min-h\65 ight:150px){.card{height:50px}}`,
])("Height-dependent CSS keeps the report readable: %s", async (style) => {
  const source = `<section><style>${style}</style><div class="card" style="${style === "height:100vh" ? style : ""}">Viewport-sized content</div></section>`;
  const document = await openMarkdownHtmlReport(
    `# Report\n\n\`\`\`html-preview\n${source}\n\`\`\`\n\n## Next steps`,
  );
  await expect(document.findByRole("status")).resolves.toHaveTextContent(
    "This section could not be displayed.",
  );
  expect(document.getByText(source)).toBeInTheDocument();
  expect(
    document.getByRole("heading", { name: "Next steps" }),
  ).toBeInTheDocument();
});

test.each([false, true])(
  "Standalone Markdown reports follow the HTML rollout switch enabled=%s",
  async (enabled) => {
    const source = "<div>Revenue card</div>";
    const document = await openMarkdownHtmlReport(
      `# Report\n\n\`\`\`html-preview\n${source}\n\`\`\``,
      { enabled },
    );
    const content = enabled
      ? document.findByTitle("HTML content")
      : document.findByText(source);
    await expect(content).resolves.toBeInTheDocument();
  },
);

test("Signed-out readers keep HTML source during the gated rollout", async () => {
  const source = "<div>Revenue card</div>";
  const document = await openMarkdownHtmlReport(
    `# Report\n\n\`\`\`html-preview\n${source}\n\`\`\``,
    { signedOut: true },
  );
  await expect(document.findByText(source)).resolves.toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("Private HTML images use authorized bytes without leaking credentials or signed URLs into the frame", async () => {
  const requests: Request[] = [];
  context.mocks.http.get(HTML_IMAGE_URL, ({ request }) => {
    requests.push(request);
    return HttpResponse.arrayBuffer(
      Uint8Array.from(atob(HTML_IMAGE_BASE64), (byte) => {
        return byte.charCodeAt(0);
      }).buffer,
      { headers: { "Content-Type": "image/png" } },
    );
  });
  const document = await openMarkdownHtmlReport(
    `# Report\n\n\`\`\`html-preview\n<section><img src="/artifacts/${HTML_IMAGE_REFERENCE}" alt="Report image"><div style="background-image:url(/artifacts/${HTML_IMAGE_REFERENCE})">Image-backed card</div></section>\n\`\`\``,
  );
  const frame = await document.findByTitle<HTMLIFrameElement>("HTML content");
  const embeddedImage = `data:image/png;base64,${HTML_IMAGE_BASE64}`;
  await waitFor(() => {
    expect(frame.srcdoc).toContain(embeddedImage);
  });
  const embedded = new DOMParser().parseFromString(frame.srcdoc, "text/html");
  expect(embedded.querySelector("img")?.getAttribute("src")).toBe(
    embeddedImage,
  );
  expect(embedded.querySelector("div")?.getAttribute("style")).toContain(
    embeddedImage,
  );
  expect(frame.srcdoc).not.toContain(HTML_IMAGE_URL);
  expect(requests.length).toBeGreaterThan(0);
  for (const request of requests) {
    expect(request.credentials).toBe("omit");
    expect(request.headers.has("authorization")).toBeFalsy();
  }
});

test("An inaccessible HTML image preserves source and surrounding Markdown", async () => {
  const source = `<section><img src="/artifacts/${HTML_IMAGE_REFERENCE}" alt="Report image"></section>`;
  const document = await openMarkdownHtmlReport(
    `# Report\n\n\`\`\`html-preview\n${source}\n\`\`\`\n\n## Next steps`,
    { imageAvailable: false },
  );
  await expect(document.findByRole("status")).resolves.toHaveTextContent(
    "This section could not be displayed.",
  );
  expect(document.getByText(source)).toBeInTheDocument();
  expect(
    document.getByRole("heading", { name: "Next steps" }),
  ).toBeInTheDocument();
});

test.each([false, true])(
  "App Markdown previews follow the HTML rollout switch enabled=%s",
  async (enabled) => {
    context.mocks.http.get(HTML_REPORT_URL, () => {
      return HttpResponse.text(
        "# Report\n\n```html-preview\n<div>Revenue card</div>\n```",
      );
    });
    context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
      return respond(200, {
        enabled: enabled ? [FeatureSwitchKey.MarkdownHtmlPreview] : [],
      });
    });
    mockAttachmentChat(context, {
      chatEvents: [
        {
          id: "html-report-message",
          role: "assistant",
          content: `[Report](${HTML_REPORT_URL})`,
          runId: ATTACHMENT_RUN_ID,
          runEventId: "html-report-output",
          sequenceNumber: 1,
          createdAt: "2026-03-10T00:00:01Z",
        },
      ],
      artifacts: [artifactFile("report.md", { contentType: "text/markdown" })],
    });
    await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
    click(await findNamedLink("Report"));
    const preview = within(await screen.findByTestId("artifact-sidebar"));
    const content = enabled
      ? preview.findByTitle("HTML content")
      : preview.findByText("<div>Revenue card</div>");
    await expect(content).resolves.toBeInTheDocument();
  },
);

test.each([
  {
    kind: "absolute artifact",
    source: `https://app.okou.ai/artifacts/${markdownImageReference}`,
  },
  { kind: "relative artifact", source: `/artifacts/${markdownImageReference}` },
  {
    kind: "authenticated attachment",
    source: `/api/web/file-url?file_id=${markdownImageId}`,
  },
])(
  "Markdown documents resolve $kind images while preserving their links",
  async ({ source }) => {
    const destination = "https://docs.example.test/whiteboard";
    mockMarkdownImageDocument(
      `## Layout reference\n\n[![Split layout](${source} "Recommended layout")](${destination})\n\n![External layout](${markdownImageExternalUrl})\n\n## Editing and recovery`,
    );
    context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
      return respond(200, {
        url: markdownImageUrl,
        downloadUrl: markdownImageUrl,
        expiresAt: "2099-01-01T00:00:00Z",
        publicUrl: null,
      });
    });
    await setupPage({
      context,
      path: `/artifacts/${markdownImageDocReference}`,
      host: "app.okou.ai",
    });
    const document = within(await screen.findByRole("document"));
    const image = await document.findByRole("img", { name: "Split layout" });
    await waitFor(() => {
      expect(image).toHaveAttribute("src", markdownImageUrl);
    });
    expect(image.closest("a")).toHaveAttribute("href", destination);
    expect(
      document.getByRole("img", { name: "External layout" }),
    ).toHaveAttribute("src", markdownImageExternalUrl);
    expect(
      document.getByRole("heading", { name: "Editing and recovery" }),
    ).toBeInTheDocument();
  },
);

test("The chat sidebar resolves embedded artifact images at document size", async () => {
  const url = `https://app.okou.ai/artifacts/${markdownImageDocReference}`;
  mockMarkdownImageDocument(
    `## Layout reference\n\n![Split layout](/artifacts/${markdownImageReference})`,
  );
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: "markdown-image-message",
        role: "assistant",
        content: `[Whiteboard PRD](${url})`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "markdown-image-event",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
    artifacts: [
      artifactFile("Whiteboard PRD.md", { url, contentType: "text/markdown" }),
    ],
  });
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
    host: "app.okou.ai",
  });
  click(await findNamedLink("Whiteboard PRD"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const image = await within(sidebar).findByRole("img", {
    name: "Split layout",
  });
  await waitFor(() => {
    expect(image).toHaveAttribute("src", markdownImageUrl);
  });
});

test("An inaccessible embedded image leaves the Markdown document readable and shows its access error", async () => {
  mockMarkdownImageDocument(
    `## Layout reference\n\n![Split layout](/artifacts/${markdownImageReference})\n\nThe draft is still editable.`,
    false,
  );
  await setupPage({
    context,
    path: `/artifacts/${markdownImageDocReference}`,
    host: "app.okou.ai",
  });
  const document = within(await screen.findByRole("document"));
  await expect(document.findByRole("status")).resolves.toHaveTextContent(
    "You can’t view this artifact",
  );
  expect(
    document.getByRole("heading", { name: "Layout reference" }),
  ).toBeInTheDocument();
  expect(
    document.getByText("The draft is still editable."),
  ).toBeInTheDocument();
});

test.each(deletionPages)(
  "shared-artifact-deletion-$id cancels then removes the owned $kind",
  async ({ kind, path }) => {
    const catalog = serveOwnedArtifact(kind);
    const finish = context.mocks.deferred<void>();
    context.mocks.api(
      artifactCatalogContract.delete,
      async ({ params, respond }) => {
        if (params.artifactId !== deletionCatalogId) {
          return respond(404, deletionMissing());
        }
        await finish.promise;
        catalog.deleted = true;
        return respond(200, { deleted: true });
      },
    );
    await setupPage({ context, path });
    const trigger = await findNamedButton("Delete");
    click(trigger);
    const first = await openDeleteConfirmation();
    expect(first).toHaveTextContent(
      kind === "thread"
        ? "Its shared link will stop working."
        : "This removes the artifact and disables its Okou links.",
    );
    click(getButtonByName("Cancel", first));
    await waitFor(() => {
      expect(trigger).toHaveFocus();
    });
    expect(first).not.toBeInTheDocument();
    expect(location.pathname).toBe(path);
    click(trigger);
    const second = await openDeleteConfirmation();
    click(getButtonByName("Delete", second));
    await waitFor(() => {
      expect(getButtonByName("Deleting…", second)).toBeDisabled();
    });
    expect(getButtonByName("Cancel", second)).toBeDisabled();
    finish.resolve();
    await expect(
      screen.findByText("No artifacts found"),
    ).resolves.toBeInTheDocument();
    expect(location.pathname).toBe("/artifacts");
  },
);

test("shared-artifact-deletion-005 retries an unavailable deletion from its open confirmation", async () => {
  const catalog = serveOwnedArtifact("file");
  let available = false;
  context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
    if (!available) {
      return respond(503, {
        error: {
          code: "SERVICE_UNAVAILABLE",
          message: "Could not delete artifact",
        },
      });
    }
    if (params.artifactId !== deletionCatalogId) {
      return respond(404, deletionMissing());
    }
    catalog.deleted = true;
    return respond(200, { deleted: true });
  });
  await setupPage({ context, path: deletionFilePath });
  click(await findNamedButton("Delete"));
  const dialog = await openDeleteConfirmation();
  click(getButtonByName("Delete", dialog));
  await expect(
    screen.findByText("Could not delete artifact"),
  ).resolves.toBeInTheDocument();
  const retry = getButtonByName("Delete", dialog);
  expect(retry).toBeEnabled();
  expect(location.pathname).toBe(deletionFilePath);
  available = true;
  click(retry);
  await expect(
    screen.findByText("No artifacts found"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/artifacts");
});

test.each(deletionPages)(
  "shared-artifact-deletion-$refresh restores keyboard deletion after the same $kind owner renews their session token",
  async ({ kind, path }) => {
    const catalog = serveOwnedArtifact(kind);
    context.mocks.api(
      artifactCatalogContract.delete,
      ({ request, params, respond }) => {
        if (
          params.artifactId !== deletionCatalogId ||
          request.headers.get("authorization") !== "Bearer renewed"
        ) {
          return respond(403, deletionMissing());
        }
        catalog.deleted = true;
        return respond(200, { deleted: true });
      },
    );
    const user = { id: "coast-owner", fullName: "Survey owner" };
    const sessionId = "survey-session";
    await setupPage({
      context,
      path,
      auth: { user, session: { id: sessionId, token: "original" } },
    });
    click(await findNamedButton("Delete"));
    const dialog = await openDeleteConfirmation();
    act(() => {
      mockClerkSessionTransitioning(true);
    });
    click(getButtonByName("Cancel", dialog));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    act(() => {
      context.mocks.clerk().user(user, { id: sessionId, token: "renewed" });
      mockClerkSessionTransitioning(false);
    });
    await waitFor(() => {
      expect(getButtonByName("Delete")).toHaveFocus();
    });
    await userEvent.keyboard("{Enter}");
    const reopened = await openDeleteConfirmation();
    click(getButtonByName("Delete", reopened));
    await expect(
      screen.findByText("No artifacts found"),
    ).resolves.toBeInTheDocument();
  },
);

test("shared-artifact-deletion-008 withdraws Delete when an owner becomes a read-only recipient", async () => {
  serveOwnedArtifact("file");
  const denied = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  context.mocks.api(
    artifactReferencesContract.ownerArtifact,
    async ({ request, respond }) => {
      if (request.headers.get("authorization") === "Bearer recipient") {
        if (!pending.settled()) {
          pending.resolve();
        }
        await denied.promise;
        return respond(404, deletionMissing());
      }
      return respond(200, { artifactId: deletionCatalogId });
    },
  );
  await setupPage({ context, path: deletionFilePath });
  await expect(findNamedButton("Delete")).resolves.toBeEnabled();
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(
      { id: "reader", fullName: "Reader" },
      { id: "reader-session", token: "recipient" },
    );
    clerk.stateChanged();
  });
  await pending.promise;
  denied.resolve();
  await waitFor(() => {
    expect(queryButtonByName("Delete")).toBeUndefined();
  });
  await expect(findNamedButton("Share")).resolves.toBeEnabled();
});

test.each([false, true])(
  "shared PPTX preview follows the fullBleedPresentationPreview switch enabled=%s",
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
    context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
      return respond(200, {
        target: { kind: "file", id: "70000000-0000-4000-8000-000000000041" },
        filename: "Field guide.pptx",
        contentType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        url: "https://media.example.test/guide.pptx",
        downloadUrl: "https://media.example.test/guide.pptx",
        expiresAt: "2099-01-01T00:00:00Z",
      });
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: "/artifacts/field024ab.pptx",
    });
    const frame = await screen.findByTitle("Field guide.pptx preview");
    expect(screen.getByRole("main")).toContainElement(frame);
    expect(getNamedButton("Enter fullscreen")).toBeEnabled();
    const stage = screen.getByTestId("artifact-dialog-stage");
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

test("a shared DOCX keeps the framed reading layout even when fullBleedPresentationPreview is enabled", async () => {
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
      enabled: [FeatureSwitchKey.FullBleedPresentationPreview],
    });
  });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      target: { kind: "file", id: "70000000-0000-4000-8000-000000000042" },
      filename: "Field notes.docx",
      contentType:
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
      url: "https://media.example.test/notes.docx",
      downloadUrl: "https://media.example.test/notes.docx",
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/artifacts/field024ab.docx",
  });
  const frame = await screen.findByTitle("Field notes.docx preview");
  expect(screen.getByRole("main")).toContainElement(frame);
  const stage = screen.getByTestId("artifact-dialog-stage");
  const content = stage.firstElementChild;
  expect.assert(content);
  expect(content).toContainElement(frame);
  expect(getComputedStyle(content).maxWidth).toBe("900px");
  expect(getComputedStyle(stage).padding).not.toBe("0px");
});

test.each([
  { id: "001", native: false },
  { id: "002", native: true },
])(
  "shared-artifact-fullscreen-$id restores the HTML reader after leaving fullscreen (native=$native)",
  async ({ native }) => {
    fullscreenBrowser(native);
    const url = "https://field-guide.example.test/index.html";
    await openFullscreenArtifact("Field guide.html", "text/html", url);
    const title = await screen.findByRole("heading", {
      name: "Field guide.html",
    });
    const banner = screen.getByRole("banner");
    const frame = await screen.findByTitle("Field guide.html preview");
    const destination = url + "#west";
    expect(frame).toHaveAttribute("src", destination);
    click(getNamedButton("Enter fullscreen", banner));
    const exit = await screen.findByLabelText("Exit fullscreen");
    expect(exit).toBeEnabled();
    expect(title).not.toBeVisible();
    expect(banner).not.toBeVisible();
    const readingArea = native
      ? document.fullscreenElement
      : screen.getByRole("main");
    expect(readingArea).toContainElement(exit);
    const fullFrame = screen.getByTitle("Field guide.html preview");
    expect(readingArea).toContainElement(fullFrame);
    expect(fullFrame).toBeVisible();
    expect(fullFrame).toHaveAttribute("src", destination);
    expect(Boolean(document.fullscreenElement)).toBe(native);
    click(exit);
    await waitFor(() => {
      return expect(getNamedButton("Enter fullscreen", banner)).toHaveFocus();
    });
    expect(banner).toBeVisible();
    expect(title).toBeVisible();
    expect(document.fullscreenElement).toBeNull();
    expect(screen.getByTitle("Field guide.html preview")).toHaveAttribute(
      "src",
      destination,
    );
  },
);

test("shared-artifact-fullscreen-003 dismisses the diagram before leaving the fullscreen document", async () => {
  fullscreenBrowser(true);
  const url = "https://media.example.test/route.md";
  context.mocks.http.get(url, () => {
    return HttpResponse.text(
      "## Field route\n\n```mermaid\nflowchart LR\nBase --> Ridge\n```",
    );
  });
  await openFullscreenArtifact("Route.md", "text/markdown", url);
  await expect(
    screen.findByRole("heading", { name: "Field route" }),
  ).resolves.toBeInTheDocument();
  const banner = screen.getByRole("banner");
  click(getNamedButton("Enter fullscreen", banner));
  const exit = await screen.findByLabelText("Exit fullscreen");
  const area = screen.getByRole("main");
  expect(document.fullscreenElement).toBe(area);
  await expect(
    within(area).findByAltText("Diagram"),
  ).resolves.toBeInTheDocument();
  click(getNamedButton("Expand diagram", area));
  const overlay = await within(area).findByRole("dialog");
  await expect(
    within(overlay).findByRole("img", { name: "diagram.svg" }),
  ).resolves.toBeInTheDocument();
  click(getNamedButton("Close", overlay));
  await waitFor(() => {
    return expect(getNamedButton("Expand diagram", area)).toHaveFocus();
  });
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(document.fullscreenElement).toBe(area);
  expect(banner).not.toBeVisible();
  click(exit);
  await waitFor(() => {
    return expect(getNamedButton("Enter fullscreen", banner)).toHaveFocus();
  });
  expect(document.fullscreenElement).toBeNull();
  expect(banner).toBeVisible();
});

test("shared-artifact-page-001 zooms and resets the image at its shared address", async () => {
  mockSharedPageImageReference();
  const navigation = context.mocks.browser.locationReplace();
  await setupPage({ context, path: sharedPagePath, host: "app.okou.ai" });
  const main = within(screen.getByRole("main"));
  await expect(
    main.findByRole("img", { name: sharedPageFilename }),
  ).resolves.toHaveAttribute("src", sharedPageImageUrl);
  expect(
    screen.getByRole("heading", { name: sharedPageFilename }),
  ).toBeInTheDocument();
  expect(document.title).toBe(`${sharedPageFilename} | Okou`);
  click(main.getByLabelText("Zoom in"));
  await waitFor(() => {
    expect(
      Number.parseInt(main.getByText(/^\d+%$/u).textContent ?? "", 10),
    ).toBeGreaterThan(100);
  });
  click(main.getByLabelText("Reset zoom"));
  await expect(main.findByText("100%")).resolves.toBeInTheDocument();
  expect(location.href).toBe(`https://app.okou.ai${sharedPagePath}`);
  expect(navigation.calls).toStrictEqual([]);
});

test("opening an editable original records the library visit and shows the file", async () => {
  const artifactId = "70000000-0000-4000-8000-000000000033";
  mockSharedPageImageReference(
    sharedPagePath.slice("/artifacts/".length),
    artifactId,
  );
  const visits: string[] = [];
  context.mocks.api(
    artifactAccessContract.visitEditorLink,
    ({ params, respond }) => {
      visits.push(params.artifactId);
      return respond(200, {});
    },
  );
  await setupPage({ context, path: sharedPagePath, host: "app.okou.ai" });
  await expect(
    screen.findByRole("img", { name: sharedPageFilename }),
  ).resolves.toHaveAttribute("src", sharedPageImageUrl);
  expect(visits).toStrictEqual([artifactId]);
  expect(location.pathname).toBe(sharedPagePath);
  await expect(findNamedLink("Okou")).resolves.toHaveAttribute(
    "href",
    "/?utm_source=artifact&utm_medium=referral&utm_campaign=shared_logo",
  );
  const link = await findNamedLink("Continue with Okou");
  const target = new URL(link.getAttribute("href") ?? "", location.href);
  expect(target.origin + target.pathname).toBe("https://app.okou.ai/");
  expect(Object.fromEntries(target.searchParams)).toStrictEqual({
    prompt: expect.stringContaining(
      new URL(sharedPagePath, location.origin).href,
    ),
    utm_source: "artifact",
    utm_medium: "referral",
    utm_campaign: "shared_continue",
  });
});

test("shared-artifact-page-003 saves the named attachment from a legacy address", async () => {
  mockSharedPageImageReference(sharedPageFileId.replaceAll("-", ""));
  const browser = context.mocks.browser.blobDownload();
  await setupPage({
    context,
    path: `/share/artifacts/${sharedPageFileId}?from=catalog#image`,
  });
  click(await findNamedButton("Download options"));
  click(await findNamedMenuItem("Download"));
  await waitFor(() => {
    expect(browser.downloads).toContainEqual({
      filename: sharedPageFilename,
      url: sharedPageDownloadUrl,
      blob: null,
    });
  });
});

test("shared-artifact-page-007 gives the signed-in reader recovery choices for a missing reference", async () => {
  unavailableReference();
  context.mocks.data.userPreferences({
    theme: "dark",
    colorTheme: "blue-horizon",
  });
  const email = "reader@example.test";
  await setupPage({
    context,
    path: sharedPagePath,
    auth: { user: { id: "reader", fullName: "Site reader", email } },
  });
  await expect(
    screen.findByText(`Signed in as ${email}`),
  ).resolves.toBeInTheDocument();
  const main = within(screen.getByRole("main"));
  expect(
    main.getByRole("heading", { name: "You can’t view this artifact" }),
  ).toBeInTheDocument();
  expect(
    main.getByText(
      /It may not exist, or it may be shared with a different account or organization\./u,
    ),
  ).toBeInTheDocument();
  expect(
    screen.getByRole("heading", { name: "Artifacts" }),
  ).toBeInTheDocument();
  await expect(findNamedButton("Switch account")).resolves.toBeEnabled();
  await expect(findNamedLink("Back to Okou")).resolves.toHaveAttribute(
    "href",
    "/?utm_source=artifact&utm_medium=referral&utm_campaign=shared_back",
  );
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute(
      "data-color-theme",
      "blue-horizon",
    );
  });
  expect(document.documentElement).toHaveAttribute("data-theme", "dark");
});

test("shared-artifact-page-008 carries the reader's return address into the account chooser", async () => {
  unavailableReference();
  const address = `${sharedPagePath}?source=mail#sheet-2`;
  await setupPage({ context, path: address });
  const handoff = context.mocks.deferred<void>();
  mockedClerk.openSignIn.mockReturnValueOnce(handoff.promise);
  const changeAccount = await findNamedButton("Switch account");
  click(changeAccount);
  const returnTo = new URL(address, location.origin).href;
  await waitFor(() => {
    expect(mockedClerk.openSignIn).toHaveBeenCalledWith(
      expect.objectContaining({
        fallbackRedirectUrl: returnTo,
        forceRedirectUrl: returnTo,
      }),
    );
  });
  expect(changeAccount).toBeDisabled();
  handoff.resolve();
  await waitFor(() => {
    expect(changeAccount).toBeEnabled();
  });
  expect(mockedClerk.signOut).not.toHaveBeenCalled();
  const reload = vi.spyOn(window.location, "reload");
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(
      { id: "editor", fullName: "Jamie Chen" },
      { id: "new", token: "new-token" },
    );
    clerk.organization({ activeOrg: { id: "editor-org", name: "Editorial" } });
    clerk.stateChanged();
  });
  expect(reload).toHaveBeenCalledOnce();
  expect(location.href).toBe(returnTo);
});

test("shared-artifact-page-010 displays the public audience alongside the image type", async () => {
  mockSharedPageImageReference();
  context.mocks.api(artifactAccessContract.getVisibility, ({ respond }) => {
    return respond(200, {
      artifactId: sharedPageFileId,
      kind: "file",
      visibility: "public",
      ownerUrl: `http://localhost${sharedPagePath}`,
      shareUrl: "https://files.example.test/public/site-plan",
      shortUrl: "https://files.example.test/public/site-plan",
      organization: { id: "org_default", name: "Default Org" },
    });
  });
  await setupPage({ context, path: sharedPagePath });
  await expect(
    screen.findByText("Image · Public access"),
  ).resolves.toBeInTheDocument();
});

test("shared-thread-snapshot-viewer-001 shares the snapshot address and downloads under a refreshed grant", async () => {
  const route = "/artifacts/coast025ab.png#inlet";
  const preview = "https://media.example.test/map.png";
  const filename = "Survey map.png";
  let downloadUrl = "https://media.example.test/maps?token=initial";
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(200, {
      url: preview,
      downloadUrl,
      sharedThreadSnapshot: true,
      preview: { filename, contentType: "image/png" },
    });
  });
  const clipboard = context.mocks.browser.clipboardWriteText();
  const browser = context.mocks.browser.blobDownload();
  const navigation = context.mocks.browser.locationAssign();
  await setupPage({ context, auth: null, host: "app.okou.ai", path: route });
  const image = await screen.findByAltText(filename);
  expect(image).toHaveAttribute("src", preview + "#inlet");
  click(await findNamedButton("Share"));
  await expect(screen.findByText("Link copied")).resolves.toBeInTheDocument();
  expect(clipboard.writes).toContain("https://app.okou.ai" + route);
  expect(screen.queryByRole("radiogroup")).not.toBeInTheDocument();
  expect(queryNamedButton("Copy link")).toBeNull();
  downloadUrl = "https://media.example.test/maps?token=renewed";
  await downloadSnapshotArtifact();
  await waitFor(() => {
    return expect(browser.downloads).toContainEqual({
      url: downloadUrl,
      filename,
      blob: null,
    });
  });
  expect(screen.getByAltText(filename)).toHaveAttribute(
    "src",
    preview + "#inlet",
  );
  expect(location.pathname + location.hash).toBe(route);
  expect(navigation.calls).toStrictEqual([]);
});

test("shared-thread-snapshot-viewer-003 previews the requested HTML slide and saves its authorized original", async () => {
  const filename = "Coast slides.html";
  const preview = `https://ps-${"253d".repeat(12)}.okou.app/index.html`;
  const original =
    "<!doctype html><section id='slide-7'>Coast survey</section>";
  const deploymentId = crypto.randomUUID();
  const downloadUrl = `https://dpl-${deploymentId}.okou.app/.okou/download/${"a".repeat(48)}?path=%2Findex.html`;
  context.mocks.api(artifactDownloadsContract.files, ({ respond }) => {
    return respond(401, {
      error: {
        code: "UNAUTHORIZED",
        message: "Sign in to access publication files",
      },
    });
  });
  context.mocks.api(artifactDownloadsContract.publicFiles, ({ respond }) => {
    return respond(200, {
      siteId: crypto.randomUUID(),
      deploymentId,
      publicSlug: "coast-slides",
      url: preview,
      manifestHash: "a".repeat(64),
      downloadExpiresAt: "2099-01-01T00:00:00.000Z",
      fileCount: 1,
      size: new TextEncoder().encode(original).length,
      files: [
        {
          path: "/index.html",
          contentType: "text/html",
          size: new TextEncoder().encode(original).length,
          sha256: createHash("sha256").update(original).digest("hex"),
          downloadUrl,
        },
      ],
    });
  });
  context.mocks.http.get(downloadUrl.split("?")[0], () => {
    return HttpResponse.html(original);
  });
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(200, {
      url: preview,
      downloadUrl,
      sharedThreadSnapshot: true,
      preview: { filename, contentType: "text/html" },
    });
  });
  const browser = context.mocks.browser.blobDownload();
  await setupPage({
    context,
    path: "/artifacts/coast025ab.html#slide-7",
    host: "app.okou.ai",
    auth: null,
  });
  const frame = await screen.findByTitle(filename + " preview");
  expect(frame).toHaveAttribute("src", preview + "#slide-7");
  expect(frame).toHaveAttribute("referrerpolicy", "origin");
  expect(frame.getAttribute("sandbox")?.split(/\s+/u).sort()).toStrictEqual([
    "allow-same-origin",
    "allow-scripts",
  ]);
  await downloadSnapshotArtifact();
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe(filename);
  });
  await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(original);
});
