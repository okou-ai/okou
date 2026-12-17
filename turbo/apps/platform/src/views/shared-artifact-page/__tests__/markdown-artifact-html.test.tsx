import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  artifactFile,
  findNamedLink,
  mockAttachmentChat,
  publicArtifactUrl,
} from "../../okou-page/__tests__/chat-attachment-test-helpers.ts";

const context = testContext();
const REFERENCE = "htmlreport01.md";
const URL = publicArtifactUrl("report.md");
const IMAGE_REFERENCE = "htmlimg001.png";
const IMAGE_URL =
  "https://media.example.test/private/report-image.png?signature=html-preview";
const IMAGE_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==";

async function openReport(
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
  context.mocks.http.get(URL, () => {
    return HttpResponse.text(source);
  });
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (params.reference === REFERENCE) {
        return respond(200, {
          target: { kind: "file", id: "70000000-0000-4000-8000-000000000032" },
          filename: "report.md",
          contentType: "text/markdown",
          url: URL,
          downloadUrl: URL,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      if (
        params.reference === IMAGE_REFERENCE &&
        options.imageAvailable !== false
      ) {
        return respond(200, {
          target: { kind: "file", id: "70000000-0000-4000-8000-000000000033" },
          filename: "report-image.png",
          contentType: "image/png",
          url: IMAGE_URL,
          downloadUrl: IMAGE_URL,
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
      url: URL,
      downloadUrl: URL,
    });
  });
  await setupPage({
    context,
    path: `/artifacts/${REFERENCE}`,
    host: "app.okou.ai",
    auth: options.signedOut ? null : undefined,
  });
  return within(await screen.findByRole("document"));
}

test("Shared Markdown reports embed closed HTML blocks without changing ordinary code or surrounding prose", async () => {
  const document = await openReport(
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
  const image = "data:image/png;base64," + IMAGE_BASE64;
  const report = await openReport(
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
  const document = await openReport(
    "# In progress\n\n```html-preview\n<div>Partial section</div>",
  );
  await expect(
    document.findByText("<div>Partial section</div>"),
  ).resolves.toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("Authored raw HTML cannot forge a report preview slot", async () => {
  const document = await openReport(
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
  const document = await openReport(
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
  const document = await openReport(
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
    const document = await openReport(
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
  const document = await openReport(
    `# Report\n\n\`\`\`html-preview\n${source}\n\`\`\``,
    { signedOut: true },
  );
  await expect(document.findByText(source)).resolves.toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("Private HTML images use authorized bytes without leaking credentials or signed URLs into the frame", async () => {
  const requests: Request[] = [];
  context.mocks.http.get(IMAGE_URL, ({ request }) => {
    requests.push(request);
    return HttpResponse.arrayBuffer(
      Uint8Array.from(atob(IMAGE_BASE64), (byte) => {
        return byte.charCodeAt(0);
      }).buffer,
      { headers: { "Content-Type": "image/png" } },
    );
  });
  const document = await openReport(
    `# Report\n\n\`\`\`html-preview\n<section><img src="/artifacts/${IMAGE_REFERENCE}" alt="Report image"><div style="background-image:url(/artifacts/${IMAGE_REFERENCE})">Image-backed card</div></section>\n\`\`\``,
  );
  const frame = await document.findByTitle<HTMLIFrameElement>("HTML content");
  const embeddedImage = `data:image/png;base64,${IMAGE_BASE64}`;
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
  expect(frame.srcdoc).not.toContain(IMAGE_URL);
  expect(requests.length).toBeGreaterThan(0);
  for (const request of requests) {
    expect(request.credentials).toBe("omit");
    expect(request.headers.has("authorization")).toBeFalsy();
  }
});

test("An inaccessible HTML image preserves source and surrounding Markdown", async () => {
  const source = `<section><img src="/artifacts/${IMAGE_REFERENCE}" alt="Report image"></section>`;
  const document = await openReport(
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
    context.mocks.http.get(URL, () => {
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
          content: `[Report](${URL})`,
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
