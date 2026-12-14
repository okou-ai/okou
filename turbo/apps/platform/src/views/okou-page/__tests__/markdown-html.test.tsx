// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { HttpResponse } from "msw";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { sessionOutputChannelName } from "@okouai/api-contracts/contracts/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "./markdown-page-test-helpers.ts";

const context = testContext();
const featureSwitches = Object.freeze({
  [FeatureSwitchKey.MarkdownHtmlPreview]: true,
});
const source = '<div style="color:green">Growth 24%</div>';
const fence = "```html-preview\n" + source + "\n```";

test("Chat waits for the committed reply before loading a streamed visual", async () => {
  const chat = createMarkdownChatFixture(context);
  const runId = crypto.randomUUID();
  const eventId = crypto.randomUUID();
  const runEventId = "growth";
  const prompt = chat.inputPrompt("Compare sales", { seqId: 1, runId });
  const rows = [prompt];
  chat.install({
    rows: () => {
      return rows;
    },
  });
  const channel = sessionOutputChannelName(
    "test-user-123",
    "org_default",
    runId,
  );
  await setupPage({ context, path: chat.path, featureSwitches });
  await screen.findByText("Compare sales");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, runId),
    ).toBeTruthy();
  });
  const chunk = (chunkIndex: number, delta: string) => {
    return context.mocks.ably.triggerOnChannel(channel, runId, {
      threadId: chat.threadId,
      runId,
      eventId,
      runEventId,
      createdAt: prompt.createdAt,
      chunkIndex,
      delta,
    });
  };
  const start = "Sales rose.\n\n" + fence.slice(0, -3);
  const end = "```\n\nMore details.";
  chunk(0, start);
  const reply = (await screen.findByText("Sales rose.")).closest(
    '[data-role="assistant"]',
  );
  expect(reply?.querySelector('[aria-busy="true"]')).toBeInTheDocument();
  expect(reply).not.toHaveTextContent("Growth 24%");
  chunk(1, end);
  await screen.findByText("More details.");
  expect(screen.queryByTitle("HTML content")).toBeNull();
  rows.push(
    chat.outputMessage(start + end, {
      seqId: 2,
      runId,
      id: eventId,
      runEventId,
    }),
    chat.runCompleted({ seqId: 3, runId }),
  );
  context.mocks.ably.trigger(chat.realtimeTopic);
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("Growth 24%");
  });
  expect(screen.getByText("More details.")).toBeInTheDocument();
});

test("Chat visuals are isolated from navigation and surrounding code examples", async () => {
  const content = [
    "```html-preview",
    '<a href="https://example.org">Report</a><script>alert(42)</script><form><input></form>',
    '<svg><a href="https://example.org"><text>Trend</text></a></svg>',
    "```",
    "",
    "```html",
    "<p>Ordinary</p>",
    "```",
    "",
    "```html-preview",
    "<p>Unfinished</p>",
  ].join("\n");
  await setupPage({
    context,
    path: completedMarkdownReply(context, content),
    featureSwitches,
  });
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("Trend");
  });
  expect(frame).toHaveAttribute("sandbox", "allow-scripts");
  const embedded = new DOMParser().parseFromString(frame.srcdoc, "text/html");
  expect(embedded.body).toHaveTextContent("Report");
  expect(embedded.querySelector("a[href],form,input")).toBeNull();
  expect(frame.srcdoc).not.toContain("alert(42)");
  const examples = Array.from(document.querySelectorAll("pre code"), (node) => {
    return node.textContent?.trimEnd();
  });
  expect(examples).toStrictEqual(["<p>Ordinary</p>", "<p>Unfinished</p>"]);
});

test("Chat keeps the visual source with the report switch off", async () => {
  await setupPage({
    context,
    path: completedMarkdownReply(context, fence),
    featureSwitches: { [FeatureSwitchKey.MarkdownHtmlPreview]: false },
  });
  await waitFor(() => {
    expect(document.querySelector("pre code")).toHaveTextContent(source);
  });
});

test("Chat refuses external background images before fetching them", async () => {
  const requests: Request[] = [];
  context.mocks.http.get(
    "https://tracker.example.test/pixel",
    ({ request }) => {
      requests.push(request);
      return new HttpResponse(null, { status: 403 });
    },
  );
  const external =
    '<section><div style="background:url(https://tracker.example.test/pixel)">Growth</div></section>';
  await setupPage({
    context,
    path: completedMarkdownReply(context, fence.replace(source, external)),
    featureSwitches,
  });
  await screen.findByText("This section could not be displayed.", {
    exact: false,
  });
  expect(screen.getByText(external)).toBeInTheDocument();
  expect(requests).toHaveLength(0);
});

test("Chat embeds authorized image bytes without disclosing the temporary URL", async () => {
  const url = "https://media.example.test/plot.png?signature=temporary";
  const bytes =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==";
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      target: { kind: "file", id: "70000000-0000-4000-8000-000000000033" },
      filename: "plot.png",
      contentType: "image/png",
      url,
      downloadUrl: url,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.arrayBuffer(
      Uint8Array.from(atob(bytes), (c) => {
        return c.charCodeAt(0);
      }).buffer,
      { headers: { "Content-Type": "image/png" } },
    );
  });
  const image =
    '<section><img src="/artifacts/htmlimg001.png" alt="Plot"></section>';
  await setupPage({
    context,
    path: completedMarkdownReply(context, fence.replace(source, image)),
    featureSwitches,
  });
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("data:image/png;base64," + bytes);
  });
  expect(frame.srcdoc).not.toContain(url);
});
