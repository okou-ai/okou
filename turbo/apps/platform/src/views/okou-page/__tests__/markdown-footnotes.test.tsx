import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  artifactFile,
  findNamedLink,
  mockAttachmentChat,
  publicArtifactUrl,
} from "./chat-attachment-test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "./markdown-page-test-helpers.ts";

const context = testContext();

const REPORT = [
  "# Cohort report",
  "",
  "The cohort[^cohort] contains 120 samples[^sample].",
  "",
  "[^cohort]: Cohorts are grouped by registration month.",
  "[^sample]: Samples with missing fields are excluded.",
].join("\n");

function footnoteTarget(reference: HTMLAnchorElement) {
  const href = reference.getAttribute("href");
  expect(href).toMatch(/^#/u);
  expect(reference).toHaveAttribute("target", "_self");
  const target = document.getElementById((href ?? "").slice(1));
  expect(target).toBeInTheDocument();
  return target;
}

test("Assistant replies render numbered footnotes with same-page return links", async () => {
  await setupPage({
    context,
    path: completedMarkdownReply(context, REPORT),
    featureSwitches: { [FeatureSwitchKey.MarkdownFootnotes]: true },
  });
  await screen.findByText("Cohorts are grouped by registration month.", {
    exact: false,
  });
  const reply = screen
    .getByRole("heading", { name: "Cohort report" })
    .closest('[data-role="assistant"]');
  const references = reply?.querySelectorAll<HTMLAnchorElement>("sup > a");
  expect(references).toHaveLength(2);
  for (const [index, text] of [
    "Cohorts are grouped by registration month.",
    "Samples with missing fields are excluded.",
  ].entries()) {
    const reference = references?.[index];
    if (!reference) {
      throw new Error("Missing footnote reference");
    }
    expect(reference).toHaveTextContent(String(index + 1));
    const target = footnoteTarget(reference);
    expect(target).toHaveTextContent(text);
    const back = target?.querySelector<HTMLAnchorElement>("a");
    expect(back).toHaveAttribute("href", `#${reference.id}`);
    expect(back).toHaveAttribute("target", "_self");
    click(reference);
    await waitFor(() => {
      expect(location.hash).toBe(reference.getAttribute("href"));
    });
    if (!back) {
      throw new Error("Missing footnote return link");
    }
    click(back);
    await waitFor(() => {
      expect(location.hash).toBe(`#${reference.id}`);
    });
  }
});

test("Replies using the same footnote label link to their own definitions", async () => {
  const chat = createMarkdownChatFixture(context);
  chat.install({
    rows: () => {
      return [
        chat.inputPrompt("Read the first report", { seqId: 1, runId: "first" }),
        chat.outputMessage(
          "First report[^cohort].\n\n[^cohort]: First cohort.",
          {
            seqId: 2,
            runId: "first",
          },
        ),
        chat.runCompleted({ seqId: 3, runId: "first" }),
        chat.inputPrompt("Read the second report", {
          seqId: 4,
          runId: "second",
        }),
        chat.outputMessage(
          "Second report[^cohort].\n\n[^cohort]: Second cohort.",
          {
            seqId: 5,
            runId: "second",
          },
        ),
        chat.runCompleted({ seqId: 6, runId: "second" }),
      ];
    },
  });
  await setupPage({
    context,
    path: chat.path,
    featureSwitches: { [FeatureSwitchKey.MarkdownFootnotes]: true },
  });
  for (const report of ["First", "Second"]) {
    const paragraph = await screen.findByText(`${report} report`, {
      exact: false,
      selector: "p",
    });
    const reference = paragraph.querySelector<HTMLAnchorElement>("sup > a");
    if (!reference) {
      throw new Error("Missing report footnote");
    }
    expect(footnoteTarget(reference)).toHaveTextContent(`${report} cohort.`);
  }
});

async function openReport(footnotes: boolean) {
  const filename = "cohort-report.md";
  const url = publicArtifactUrl(filename);
  context.mocks.http.get(url, () => {
    return HttpResponse.text(REPORT);
  });
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: "footnote-document-message",
        role: "assistant",
        content: `[Cohort report](${url})`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "footnote-document-output",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
    artifacts: [artifactFile(filename, { contentType: "text/markdown" })],
  });
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
    featureSwitches: { [FeatureSwitchKey.MarkdownFootnotes]: footnotes },
  });
  click(await findNamedLink("Cohort report"));
  const preview = within(await screen.findByTestId("artifact-sidebar"));
  const report = await preview.findByRole("document");
  await within(report).findByText("Samples with missing fields are excluded.", {
    exact: false,
  });
  return report;
}

test("Markdown artifact previews render footnote definitions and references", async () => {
  const report = await openReport(true);
  const references = report.querySelectorAll<HTMLAnchorElement>("sup > a");
  expect(references).toHaveLength(2);
  for (const reference of references) {
    expect(report).toContainElement(footnoteTarget(reference));
  }
});

test("Replies retain literal footnote syntax when the switch is disabled", async () => {
  await setupPage({
    context,
    path: completedMarkdownReply(context, REPORT),
    featureSwitches: { [FeatureSwitchKey.MarkdownFootnotes]: false },
  });
  await expect(
    screen.findByText("The cohort[^cohort] contains 120 samples[^sample]."),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText(/\[\^cohort\]: Cohorts are grouped/),
  ).toBeInTheDocument();
});

test("Document previews retain literal footnote syntax when the switch is disabled", async () => {
  const report = await openReport(false);
  expect(
    within(report).getByText(
      "The cohort[^cohort] contains 120 samples[^sample].",
    ),
  ).toBeInTheDocument();
  expect(
    within(report).getByText(/\[\^cohort\]: Cohorts are grouped/),
  ).toBeInTheDocument();
});

test("Bare URLs stop before footnote references and adjacent CJK notes", async () => {
  const docUrl = "https://example.com/doc";
  const noteUrl = "https://example.com/fn";
  await setupPage({
    context,
    path: completedMarkdownReply(
      context,
      `参考 ${docUrl}[^1]（详情）\n\n[^1]: ${noteUrl}（脚注）`,
    ),
    featureSwitches: { [FeatureSwitchKey.MarkdownFootnotes]: true },
  });
  const docLink = await findNamedLink(docUrl);
  expect(docLink).toHaveAttribute("href", docUrl);
  const paragraph = docLink.closest("p");
  expect(paragraph).toBeInTheDocument();
  const reference = paragraph?.querySelector<HTMLAnchorElement>("sup > a");
  if (!reference) {
    throw new Error("Missing footnote reference after bare URL");
  }
  const target = footnoteTarget(reference);
  expect(target).toBeInTheDocument();
  const noteLink = await findNamedLink(noteUrl);
  expect(noteLink).toHaveAttribute("href", noteUrl);
  expect(target).toContainElement(noteLink);
  expect(target).toHaveTextContent(`${noteUrl}（脚注）`);
});
