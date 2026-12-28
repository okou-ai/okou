import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { sessionOutputChannelName } from "@okouai/api-contracts/contracts/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import mermaid from "@okouai/mermaid-lite";
import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  testContext,
  chatEventRowsResponse,
  warmMermaidParser,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  artifactFile,
  findNamedLink,
  mockAttachmentChat,
  publicArtifactUrl,
} from "./chat-attachment-test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
} from "./chat-capability-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { promptEvent, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "./markdown-page-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
warmMermaidParser();

const FAILING = "flowchart LR\n  Intake --> Triage";
const SURVIVING = "flowchart LR\n  Draft --> Review";

function expandActions(): HTMLElement[] {
  return queryAllByRoleFast("button").filter((button) => {
    return button.getAttribute("aria-label") === "Expand diagram";
  });
}

test("A failed Mermaid layout leaves its source readable and other diagrams usable", async () => {
  // The browser layout engine cannot lay out the first diagram.
  const render = mermaid.render;
  vi.spyOn(mermaid, "render").mockImplementation((id, code) => {
    return code === FAILING
      ? Promise.reject(new Error("Diagram layout failed"))
      : render(id, code);
  });
  installCapabilityChat({
    events: completedConversation(
      [
        "Two process views:",
        "",
        "```mermaid",
        FAILING,
        "```",
        "",
        "```mermaid",
        SURVIVING,
        "```",
      ].join("\n"),
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const failedSource = await screen.findByText(/Intake --> Triage/u);
  expect(failedSource.closest("code, pre")).not.toBeNull();
  // Only the surviving diagram rendered, so it alone offers expansion.
  const expand = await waitFor(() => {
    const actions = expandActions();
    expect(actions).toHaveLength(1);
    expect(actions[0]).toBeEnabled();
    return actions[0] as HTMLElement;
  });

  click(expand);

  await expect(
    screen.findByTestId("artifact-sidebar"),
  ).resolves.toBeInTheDocument();
});

test("Plain replies do not initialize Mermaid", async () => {
  const initialize = vi.spyOn(mermaid, "initialize");
  installCapabilityChat({
    events: completedConversation("Plain status update without diagrams."),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await screen.findByText("Plain status update without diagrams.");
  expect(initialize).not.toHaveBeenCalled();
});

test("Concurrent diagrams initialize Mermaid once", async () => {
  const initialize = vi.spyOn(mermaid, "initialize");
  installCapabilityChat({
    events: completedConversation(
      ["```mermaid", FAILING, "```", "", "```mermaid", SURVIVING, "```"].join(
        "\n",
      ),
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await waitFor(() => {
    expect(expandActions()).toHaveLength(2);
  });
  expect(initialize).toHaveBeenCalledTimes(1);
});

const MATH_FILENAME = "subshell-closure.md";
const MATH_DOCUMENT = [
  "# Subshell closure",
  "",
  String.raw`The inline count \(1s^2\,2s^2\) closes the shell.`,
  "",
  String.raw`\[ \mathrm C^{2+}\!:1s^2\,2s^2, \qquad \mathrm{Ni}^{2-}\!:[\mathcal K_{26}]\,4d^4. \tag{19} \]`,
  "",
  "$$",
  String.raw`E = mc^2`,
  "$$",
  "",
  "Lunch costs $5 to $10.",
  "",
  "```",
  String.raw`\[ z = 1 \]`,
  "```",
].join("\n");

async function openMathDocument() {
  const url = publicArtifactUrl(MATH_FILENAME);
  context.mocks.http.get(url, () => {
    return HttpResponse.text(MATH_DOCUMENT);
  });
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: "math-document-message",
        role: "assistant",
        content: `The [${MATH_FILENAME}](${url}) is ready.`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "math-document-output",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
    artifacts: [artifactFile(MATH_FILENAME, { contentType: "text/markdown" })],
  });
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
  click(await findNamedLink(MATH_FILENAME));
  return within(await screen.findByTestId("artifact-sidebar")).findByRole(
    "document",
  );
}

test("Markdown artifact previews render explicit formulas like Agent messages", async () => {
  const document = await openMathDocument();

  await waitFor(() => {
    expect(
      document.querySelectorAll('[data-math-status="rendered"]'),
    ).toHaveLength(3);
  });
  for (const formula of document.querySelectorAll(
    '[data-math-status="rendered"]',
  )) {
    expect(formula.querySelector("math")).not.toBeNull();
  }
  expect(
    [...document.querySelectorAll('[data-math-status="rendered"]')].map(
      (formula) => {
        return formula.tagName;
      },
    ),
  ).toStrictEqual(["SPAN", "DIV", "DIV"]);
  expect(within(document).getByText("Lunch costs $5 to $10.")).toBeVisible();
  const code = document.querySelector("pre code");
  expect(code?.textContent?.trim()).toBe(String.raw`\[ z = 1 \]`);
  expect(code?.querySelector("[data-math-status]")).toBeNull();
});

const artifactPrefix = "https://cdn.okou.io/artifacts/field-team/run/";

async function markdownArtifactConversation(text: string) {
  const chat = createMarkdownChatFixture(context);
  chat.install({
    rows: () => {
      return [
        chat.outputMessage(text, { seqId: 1 }),
        chat.runCompleted({ seqId: 2 }),
      ];
    },
  });
  await setupPage({ context, path: chat.path });
}

test("markdown-artifacts-001 five contexts keep their own labels for the same image", async () => {
  const url = artifactPrefix + "report.png";
  await markdownArtifactConversation(
    [
      "[Key screenshot](" + url + ")",
      "- [List evidence](" + url + ")",
      "> [Quoted result](" + url + ")",
      "| Review |\n| --- |\n| [Table detail](" + url + ") |",
      "[Reference view][map]",
      "[map]: " + url,
    ].join("\n\n"),
  );
  for (const [label, tag] of [
    ["Key screenshot", "p"],
    ["List evidence", "li"],
    ["Quoted result", "blockquote"],
    ["Table detail", "td"],
    ["Reference view", "p"],
  ]) {
    const link = await findAction("link", label);
    expect(link).toHaveAttribute("href", url);
    expect(link.closest(tag)).toBeInTheDocument();
  }
  click(await findAction("link", "Key screenshot"));
  await waitFor(() => {
    return expect(
      document.querySelector(
        '[data-testid="artifact-sidebar"] img[src="' + url + '"]',
      ),
    ).toBeVisible();
  });
});

test("markdown-artifacts-003 artifact links advertise their file types while an external image stays a plain link", async () => {
  const samples = [
    ["png", "image"],
    ["mp4", "video"],
    ["html", "website"],
    ["pdf", "document"],
    ["xlsx", "spreadsheet"],
    ["pptx", "presentation"],
    ["mp3", "audio"],
    ["ts", "code"],
    ["zip", "archive"],
    ["bin", "file"],
  ];
  await markdownArtifactConversation(
    [
      ...samples.map(([ext, kind]) => {
        return (
          "[" + kind + " sample](" + artifactPrefix + "report." + ext + ")"
        );
      }),
      "[Remote diagram](https://outside.example.org/picture.png)",
    ].join("\n\n"),
  );
  for (const [ext, kind] of samples) {
    const link = await findAction("link", kind + " sample");
    expect(link).toHaveAttribute("href", artifactPrefix + "report." + ext);
    expect(
      within(link).getByTestId("markdown-artifact-link-icon-" + kind),
    ).toBeVisible();
  }
  const external = await findAction("link", "Remote diagram");
  expect(external.querySelector("svg")).toBeNull();
});

test("markdown-artifacts-004 type icons follow the actual URL despite presentation query parameters and a descriptive title", async () => {
  const deckUrl = artifactPrefix + "Q4.PPTX?edition=2",
    site = artifactPrefix + "overview.html";
  await markdownArtifactConversation(
    "[Field data](" + deckUrl + ") and [Regional workbook](" + site + ")",
  );
  for (const [name, kind, href] of [
    ["Field data", "presentation", deckUrl],
    ["Regional workbook", "website", site],
  ]) {
    const link = await findAction("link", name);
    expect(link).toHaveAttribute("href", href);
    expect(
      within(link).getByTestId("markdown-artifact-link-icon-" + kind),
    ).toBeVisible();
  }
});

test("markdown-artifacts-006 a bare artifact opens its image while a fenced address remains literal", async () => {
  const url = artifactPrefix + "rain.png",
    example = "https://guide.example.org/how";
  await markdownArtifactConversation(
    [url, "", "```text", example, "```"].join("\n"),
  );
  const code = await screen.findByText(
    (_text, element) => {
      return element?.textContent === example + "\n";
    },
    { selector: "pre code" },
  );
  expect(code).toBeVisible();
  expect(code.querySelector("a")).toBeNull();
  const link = await findAction("link", url);
  click(link);
  await waitFor(() => {
    return expect(
      document.querySelector(
        '[data-testid="artifact-sidebar"] img[src="' + url + '"]',
      ),
    ).toBeVisible();
  });
});

test("a bare artifact URL followed by CJK punctuation stays recognized and leaves the note outside the link", async () => {
  const url = artifactPrefix + "report.png";
  await markdownArtifactConversation(`附图：${url}（已导出）`);
  const link = await findAction("link", url);
  expect(link).toHaveAttribute("href", url);
  expect(
    within(link).getByTestId("markdown-artifact-link-icon-image"),
  ).toBeInTheDocument();
  expect(link.closest("p")?.textContent).toBe(`附图：${url}（已导出）`);
});

const FOOTNOTE_REPORT = [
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
    path: completedMarkdownReply(context, FOOTNOTE_REPORT),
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

async function openFootnoteReport() {
  const filename = "cohort-report.md";
  const url = publicArtifactUrl(filename);
  context.mocks.http.get(url, () => {
    return HttpResponse.text(FOOTNOTE_REPORT);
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
  const report = await openFootnoteReport();
  const references = report.querySelectorAll<HTMLAnchorElement>("sup > a");
  expect(references).toHaveLength(2);
  for (const reference of references) {
    expect(report).toContainElement(footnoteTarget(reference));
  }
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

const mermaidFlow = "```mermaid\nflowchart LR\n  Draft --> Review\n```";
const mermaidSequence = "```mermaid\nsequenceDiagram\n Alice->>Bob: Approve";

test("markdown-mermaid-003 closing the live fence replaces readable source with an expandable diagram", async () => {
  const chat = createMarkdownChatFixture(context),
    runId = crypto.randomUUID(),
    eventId = crypto.randomUUID();
  const prompt = chat.inputPrompt("Diagram the handoff", { seqId: 1, runId });
  chat.install({
    rows: () => {
      return [prompt];
    },
  });
  const channel = sessionOutputChannelName(
    "test-user-123",
    "org_default",
    runId,
  );

  await setupPage({ context, path: chat.path });
  await screen.findByText("Diagram the handoff");
  await waitFor(() => {
    return expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, runId),
    ).toBeTruthy();
  });
  const chunk = (chunkIndex: number, delta: string) => {
    return context.mocks.ably.triggerOnChannel(channel, runId, {
      runId,
      eventId,
      threadId: chat.threadId,
      runEventId: "diagram-message",
      createdAt: prompt.createdAt,
      chunkIndex,
      delta,
    });
  };
  chunk(0, mermaidFlow + "\n\n" + mermaidSequence);
  await expect(
    screen.findByRole("img", { name: "Diagram" }),
  ).resolves.toBeVisible();
  const partial = await waitFor(() => {
    const code = [...document.querySelectorAll("pre code")].find((node) => {
      return node.textContent?.includes("Alice->>Bob: Approve");
    });
    expect(code).toBeVisible();
    return code;
  });
  expect(screen.getAllByLabelText("Expand diagram")).toHaveLength(1);
  chunk(1, "\n```");
  await waitFor(() => {
    return expect(screen.getAllByRole("img", { name: "Diagram" })).toHaveLength(
      2,
    );
  });
  expect(partial).not.toBeVisible();
  expect(screen.getAllByLabelText("Expand diagram")).toHaveLength(2);
});

test("markdown-mermaid-001 A finished diagram opens from its inline image and returns to both inline diagrams", async () => {
  const path = completedMarkdownReply(
    context,
    [mermaidFlow, mermaidSequence + "\n```"].join("\n\n"),
  );
  await setupPage({ context, path });
  await waitFor(() => {
    return expect(screen.getAllByLabelText("Expand diagram")).toHaveLength(2);
  });
  let reads = 0;
  context.mocks.api(chatThreadEventsContract.rows, ({ query, respond }) => {
    reads++;
    return respond(200, chatEventRowsResponse([], query));
  });
  click(screen.getAllByLabelText("Expand diagram")[0]!);
  const close = await findFastControl("button", "Close artifact");
  const side = screen.getByTestId("artifact-sidebar");
  const image = await within(side).findByRole("img");
  const url = image.getAttribute("src");
  expect(url).toMatch(/^blob:/);
  expect(reads).toBe(0);
  const revoked = vi.spyOn(URL, "revokeObjectURL");
  click(close);
  await waitFor(() => {
    return expect(revoked).toHaveBeenCalledWith(url);
  });
  expect(side).not.toBeInTheDocument();
  const diagrams = screen.getAllByRole("img", { name: "Diagram" });
  expect(diagrams).toHaveLength(2);
  for (const diagram of diagrams) {
    expect(diagram).toBeVisible();
  }
});

test("An artifact library deep link renders the second diagram from its message without a mounted chat", async () => {
  const chat = createMarkdownChatFixture(context);
  const message = chat.outputMessage(
    ["```mermaid\ninvalid\n```", mermaidFlow].join("\n\n"),
    { seqId: 2 },
  );
  chat.install({
    rows: () => {
      return [
        chat.inputPrompt("Review", { seqId: 1 }),
        message,
        chat.runCompleted({ seqId: 3 }),
      ];
    },
  });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });
  const params = new URLSearchParams({
    pnl_type: "attachment",
    pnl_threadId: chat.threadId,
    pnl_attachmentId: "diagram:1:" + message.id,
  });
  await setupPage({ context, path: "/artifacts?" + params.toString() });
  const side = await screen.findByTestId("artifact-sidebar");
  const image = await within(side).findByRole("img");
  expect(image.getAttribute("src")).toMatch(/^blob:/);
  expect(location.pathname).toBe("/artifacts");
});

const markdownReaderUser = Object.freeze({
  id: "markdown-reader",
  fullName: "Coastal Reader",
});
const markdownReaderOrg = Object.freeze({
  id: "org_markdown",
  name: "Harbor",
});

async function fromInstructions(run: string) {
  const events = [
    promptEvent({
      id: crypto.randomUUID(),
      seqId: 1,
      text: "Read the harbor report",
      runId: run,
    }),
  ];
  mockChatLifecycle(context, {
    threadTitle: "Harbor report chat",
    threadId: RUN_THREAD_ID,
    chatEvents: events,
    activeRunIds: [run],
  });
  await setupPage({
    context,
    path: "/?settings=my-okou",
    auth: {
      user: markdownReaderUser,
      organization: {
        activeOrg: markdownReaderOrg,
        memberships: [{ id: markdownReaderOrg.id }],
      },
    },
    featureSwitches: {
      [FeatureSwitchKey.OkouDebug]: true,
    },
  });
  const settings = await screen.findByRole("dialog");
  const instructions = await findFastControl("tab", "Instructions", settings);
  click(instructions);
  await waitFor(() => {
    expect(new URL(location.href).searchParams.get("focus")).toBe(
      "instructions",
    );
    expect(instructions).toHaveAttribute("aria-selected", "true");
  });
  click(await findFastControl("button", "Close", settings));
  click(await findFastControl("link", /Harbor report chat/));
  await screen.findByText("Read the harbor report");
  expect(location.pathname).toBe("/chats/" + RUN_THREAD_ID);
}

test("markdown-parser-isolation-002 an unfinished reply keeps bold and literal plus signs after visiting Instructions", async () => {
  const run = crypto.randomUUID();
  await fromInstructions(run);
  const channel = sessionOutputChannelName(
      markdownReaderUser.id,
      markdownReaderOrg.id,
      run,
    ),
    eventId = crypto.randomUUID();
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, run),
    ).toBeTruthy();
  });
  function chunk(chunkIndex: number, delta: string) {
    context.mocks.ably.triggerOnChannel(channel, run, {
      threadId: RUN_THREAD_ID,
      runId: run,
      eventId,
      runEventId: "harbor-progress",
      createdAt: "2026-08-01T09:00:00Z",
      chunkIndex,
      delta,
    });
  }
  chunk(0, "**Status** ++Reply");
  await screen.findByText(/\+\+Reply$/);
  chunk(1, "+");
  const literal = await screen.findByText(/\+\+Reply\+$/),
    bubble = literal.closest('[data-role="assistant"]');
  if (!(bubble instanceof HTMLElement)) {
    throw new Error("No rendered assistant reply");
  }
  expect(
    within(bubble).getByText("Status").closest("strong"),
  ).toBeInTheDocument();
  expect(bubble.querySelector("u")).toBeNull();
});
