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

async function openReport(source: string) {
  context.mocks.http.get(URL, () => {
    return HttpResponse.text(source);
  });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      target: { kind: "file", id: "70000000-0000-4000-8000-000000000032" },
      filename: "report.md",
      contentType: "text/markdown",
      url: URL,
      downloadUrl: URL,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  await setupPage({
    context,
    path: `/artifacts/${REFERENCE}`,
    host: "app.okou.ai",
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

test("An incomplete HTML fence remains readable source in a truncated report", async () => {
  const document = await openReport(
    "# In progress\n\n```html-preview\n<div>Partial section</div>",
  );
  expect(
    await document.findByText("<div>Partial section</div>"),
  ).toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("Authored raw HTML cannot forge a report preview slot", async () => {
  const document = await openReport(
    '# Report\n\n<div data-okou-html-preview="authored">Ordinary content</div>',
  );
  expect(await document.findByText("Ordinary content")).toBeInTheDocument();
  expect(document.queryByTitle("HTML content")).not.toBeInTheDocument();
});

test("An unsupported HTML section preserves its source and the rest of the report", async () => {
  const source =
    '<section><div style="height:100vh">Viewport-sized content</div></section>';
  const document = await openReport(
    `# Report\n\n\`\`\`html-preview\n${source}\n\`\`\`\n\n## Next steps`,
  );
  expect(await document.findByRole("status")).toHaveTextContent(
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
    if (enabled) {
      const frame =
        await preview.findByTitle<HTMLIFrameElement>("HTML content");
      await waitFor(() => {
        return expect(frame.srcdoc).toContain("Revenue card");
      });
    } else {
      expect(
        await preview.findByText("<div>Revenue card</div>"),
      ).toBeInTheDocument();
    }
  },
);
