// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { HttpResponse } from "msw";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { sessionOutputChannelName } from "@okouai/api-contracts/contracts/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "./markdown-page-test-helpers.ts";
import {
  mockChatGeometry,
  requiredElement,
} from "./chat-conversation-locator-test-helpers.ts";

const context = testContext();
const featureSwitches = Object.freeze({
  [FeatureSwitchKey.MarkdownHtmlPreview]: true,
});
const source = '<div style="color:green">Growth 24%</div>';
const fence = "```html-preview\n" + source + "\n```";

async function startStreamingReply() {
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
  const save = (content: string) => {
    rows.push(
      chat.outputMessage(content, {
        seqId: 2,
        runId,
        id: eventId,
        runEventId,
      }),
      chat.runCompleted({ seqId: 3, runId }),
    );
    context.mocks.ably.trigger(chat.realtimeTopic);
  };
  return { chunk, save };
}

test("Chat paints a partial visual and keeps its frame as the fence closes and the reply is saved", async () => {
  const { chunk, save } = await startStreamingReply();
  const start = "Sales rose.\n\n" + fence.slice(0, -3) + "<svg><text>Trend";
  const end = "</text></svg>\n```\n\nMore details.";
  chunk(0, start);
  const reply = (await screen.findByText("Sales rose.")).closest(
    '[data-role="assistant"]',
  );
  expect(reply?.querySelector('[aria-busy="true"]')).toBeInTheDocument();
  expect(reply).not.toHaveTextContent("Growth 24%");
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("Growth 24%");
  });
  const initial = frame.srcdoc;
  const embedded = new DOMParser().parseFromString(initial, "text/html");
  expect(embedded.querySelector("svg")).toBeNull();
  chunk(1, end);
  await screen.findByText("More details.");
  expect(screen.getByTitle("HTML content")).toBe(frame);
  expect(frame.closest("[aria-busy]")).toHaveAttribute("aria-busy", "false");
  expect(frame.srcdoc).toBe(initial);
  save(start + end + " Saved.");
  await screen.findByText("More details. Saved.");
  expect(screen.getByTitle("HTML content")).toBe(frame);
  expect(frame.srcdoc).toBe(initial);
});

test("Chat waits for a complete style and drops a cancelled preview when the saved fence is incomplete", async () => {
  const { chunk, save } = await startStreamingReply();
  const start = "```html-preview\n<style>p{color:green";
  chunk(0, start);
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  expect(frame.srcdoc).toBe("");
  const middle = "}</style><p>Sales</p>";
  chunk(1, middle);
  await waitFor(() => {
    expect(frame.srcdoc).toContain("<p>Sales</p>");
  });
  const tail = "<p>Returns";
  chunk(2, tail);
  save(start + middle + tail);
  await waitFor(() => {
    expect(document.querySelector("pre code")).toHaveTextContent("Returns");
  });
  expect(screen.queryByTitle("HTML content")).toBeNull();
});

test("Chat defers image loading while streaming and rejects an external image when its fence closes", async () => {
  const requests: Request[] = [];
  const url = "https://tracker.example.test/image";
  context.mocks.http.get(url, ({ request }) => {
    requests.push(request);
    return new HttpResponse(null, { status: 403 });
  });
  const { chunk } = await startStreamingReply();
  const content = '<p>Growth</p><img src="' + url + '">';
  chunk(0, "```html-preview\n" + content);
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("Growth");
  });
  expect(frame.srcdoc).not.toContain(url);
  chunk(1, "\n```\n\nStill writing.");
  await screen.findByText("Still writing.");
  await screen.findByText("This section could not be displayed.", {
    exact: false,
  });
  expect(screen.getByText(content)).toBeInTheDocument();
  expect(requests).toHaveLength(0);
});

async function openScrollablePreview() {
  mockChatGeometry();
  await setupPage({
    context,
    path: completedMarkdownReply(context, fence + "\n\nLast line."),
    featureSwitches,
  });
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  const pane = requiredElement("[data-scroll-container]");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("Growth 24%");
    expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
  });

  // Happy DOM has no iframe layout. Model the height the sandbox reports
  // after the transcript has already aligned to its placeholder.
  const rest = pane.scrollHeight - Number(frame.height);
  Object.defineProperty(pane, "scrollHeight", {
    configurable: true,
    get() {
      return rest + Number(frame.height);
    },
  });
  const session = new DOMParser()
    .parseFromString(frame.srcdoc, "text/html")
    .querySelector<HTMLScriptElement>("script[data-session]")?.dataset.session;
  const report = (data: Record<string, unknown>) => {
    fireEvent(
      window,
      new MessageEvent("message", {
        origin: "null",
        source: frame.contentWindow,
        data: { session, ...data },
      }),
    );
  };

  const reportHeight = (height: number) => {
    report({ type: "markdown-html-height", height });
  };
  const reportHeightAtBottom = async (height: number) => {
    reportHeight(height);
    await waitFor(() => {
      expect(frame.height).toBe(String(height));
      expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
    });
  };

  // Opening alignment can still be in flight at the placeholder's bottom.
  await reportHeightAtBottom(1600);
  fireEvent.scroll(pane);
  return { frame, pane, report, reportHeight, reportHeightAtBottom };
}

test("Opening a chat follows late HTML preview heights until the reader scrolls up", async () => {
  const { frame, pane, reportHeight } = await openScrollablePreview();
  fireEvent.wheel(pane, { deltaY: -pane.scrollTop });
  pane.scrollTop = 0;
  fireEvent.scroll(pane);
  await findFastControl("button", "Scroll to bottom");
  reportHeight(1800);
  expect(frame.height).toBe("1800");
  expect(pane.scrollTop).toBe(0);
});

test.each(["before", "after"])(
  "The bottom button follows preview wheel input delivered %s the chat scroll",
  async (delivery) => {
    const { pane, report, reportHeightAtBottom } =
      await openScrollablePreview();
    const bottom = pane.scrollHeight - pane.clientHeight;

    // A wheel in the sandbox scrolls the parent without bubbling to it.
    const wheelTo = (top: number) => {
      const gesture = {
        type: "markdown-html-wheel",
        direction: Math.sign(top - pane.scrollTop),
        startedAt: performance.timeOrigin + performance.now(),
      };
      if (delivery === "before") {
        report(gesture);
      }
      pane.scrollTop = top;
      fireEvent.scroll(pane);
      fireEvent(pane, new Event("scrollend"));
      if (delivery === "after") {
        report(gesture);
      }
    };

    wheelTo(bottom - 180);
    await findFastControl("button", "Scroll to bottom");
    wheelTo(bottom);
    await waitFor(() => {
      expect(queryFastControl("button", "Scroll to bottom")).toBeNull();
    });
    await reportHeightAtBottom(1800);
  },
);

test("A stale preview gesture cannot turn a layout shift into a reading position", async () => {
  const { pane, report, reportHeightAtBottom } = await openScrollablePreview();
  pane.scrollTop -= 180;
  fireEvent.scroll(pane);
  fireEvent(pane, new Event("scrollend"));
  report({
    type: "markdown-html-wheel",
    direction: -1,
    startedAt: performance.timeOrigin + performance.now() - 1000,
  });
  await reportHeightAtBottom(1800);
  expect(queryFastControl("button", "Scroll to bottom")).toBeNull();
});

test("A chat preview follows theme changes and keeps authored colors", async () => {
  const media = context.mocks.browser.matchMedia(false);
  context.mocks.data.userPreferences({ theme: "system" });
  await setupPage({
    context,
    path: completedMarkdownReply(
      context,
      fence.replace(source, `<section>${source}</section>`),
    ),
    featureSwitches,
  });
  const checkPreview = (theme: string) => {
    const frame = screen.getByTitle<HTMLIFrameElement>("HTML content");
    const embedded = new DOMParser().parseFromString(frame.srcdoc, "text/html");
    const style = embedded.querySelector("style");
    expect(style).toHaveTextContent(`color-scheme:${theme}`);
    expect(style).toHaveTextContent("color:CanvasText");
    expect(style).toHaveTextContent("background:transparent");
    expect(embedded.body).toHaveTextContent("Growth 24%");
    expect(embedded.querySelector("div")?.getAttribute("style")).toContain(
      "color:green",
    );
  };
  await waitFor(() => {
    checkPreview("light");
  });
  media.setMatches((query) => {
    return query === "(prefers-color-scheme: dark)";
  });
  await waitFor(() => {
    checkPreview("dark");
  });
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

const image =
  '<section><img src="/artifacts/htmlimg001.png" alt="Plot"></section>';
const imageGrant = Object.freeze({
  target: { kind: "file" as const, id: "70000000-0000-4000-8000-000000000033" },
  filename: "plot.png",
  contentType: "image/png",
  url: "https://media.example.test/plot.png?signature=temporary",
  downloadUrl: "https://media.example.test/plot.png?signature=temporary",
  expiresAt: "2099-01-01T00:00:00Z",
});

test("Chat embeds authorized image bytes without disclosing the temporary URL", async () => {
  const { url } = imageGrant;
  const bytes =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==";
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, imageGrant);
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.arrayBuffer(
      Uint8Array.from(atob(bytes), (c) => {
        return c.charCodeAt(0);
      }).buffer,
      { headers: { "Content-Type": "image/png" } },
    );
  });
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

test("Leaving a chat cancels the iframe's image download", async () => {
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, imageGrant);
  });
  context.mocks.http.get(imageGrant.url, async ({ request }) => {
    started.resolve(request.signal);
    await release.promise;
    return HttpResponse.error();
  });
  await setupPage({
    context,
    path: completedMarkdownReply(context, fence.replace(source, image)),
    featureSwitches,
  });
  await screen.findByTitle("HTML content");
  const request = await started.promise;
  expect(request.aborted).toBeFalsy();
  click(screen.getByText("New chat", { selector: "a span" }));
  await waitFor(() => {
    expect(request.aborted).toBeTruthy();
  });
  release.resolve();
});

test("Multiple html-preview blocks in one reply render rewritten styles independently", async () => {
  const first = "<style>p{padding:8px}</style><p>Growth 24%</p>";
  const second = "<style>p{margin:4px}</style><p>Margin 18%</p>";
  const twoBlocks = `${fence.replace(source, first)}\n\n${fence.replace(source, second)}`;
  await setupPage({
    context,
    path: completedMarkdownReply(context, twoBlocks),
    featureSwitches,
  });
  const frames = await screen.findAllByTitle<HTMLIFrameElement>("HTML content");
  expect(frames).toHaveLength(2);
  await waitFor(() => {
    expect(frames[0]?.srcdoc).toContain("Growth 24%");
    expect(frames[0]?.srcdoc).toContain("padding:8px");
    expect(frames[1]?.srcdoc).toContain("Margin 18%");
    expect(frames[1]?.srcdoc).toContain("margin:4px");
  });
});
