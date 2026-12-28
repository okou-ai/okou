import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { object, string } from "zod";

import { browserRecoveryClock } from "../../../__tests__/browser-recovery-clock.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  createTestRuntime,
  testContext,
} from "../../__tests__/test-helpers.ts";
import {
  arrangeNativePage,
  expectStreamingAt,
} from "../../../views/browser-session/__tests__/browser-native-page-fixture.ts";

const context = testContext();

test("Moving a page during attachment releases its late session and leaves the original page interactive", async () => {
  const estuary = {
    targetId: "estuary",
    url: "https://estuary.example",
    title: "Estuary",
    windowId: 5,
  };
  const bay = {
    targetId: "bay",
    url: "https://bay.example",
    title: "Bay",
    windowId: 5,
  };
  const { cdp, openPage } = arrangeNativePage(
    context,
    { targets: [estuary, bay] },
    5,
  );
  await openPage();
  await expectStreamingAt(estuary.url);
  const attach = cdp.holdNext("Target.attachToTarget", bay.targetId);
  await userEvent.click(
    screen.getByLabelText(bay.title, { selector: '[role="tab"]' }),
  );
  const response = object({ result: object({ sessionId: string() }) }).parse(
    JSON.parse(await attach.received),
  );
  cdp.move(bay.targetId, 7);
  await waitFor(() => {
    expect(
      screen.queryByLabelText(bay.title, { selector: '[role="tab"]' }),
    ).toBeNull();
  });
  await attach.release();
  await waitFor(() => {
    expect(cdp.detached).toContain(response.result.sessionId);
  });
  await expectStreamingAt(estuary.url);
  const entry = screen.getByLabelText("Remote browser input");
  await userEvent.click(entry);
  fireEvent.input(entry, {
    data: "return tide",
    inputType: "insertText",
    target: { value: "return tide" },
  });
  await waitFor(() => {
    expect(cdp.inputForTarget(estuary.targetId)).toContainEqual(
      expect.objectContaining({
        params: expect.objectContaining({ text: "return tide" }),
      }),
    );
  });
});

test("Leaving during display preparation closes both sockets without reporting the late clock failure", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  vi.spyOn(
    HTMLCanvasElement.prototype,
    "getBoundingClientRect",
  ).mockReturnValue(new DOMRect(0, 0, 900, 600));
  const owner = createTestRuntime(context);
  const { cdp, openPage } = arrangeNativePage(context);
  const clock = cdp.holdNext("capture-clock");
  await openPage(owner);
  await clock.received;
  owner.dispose(new DOMException("Viewer left", "AbortError"));
  await waitFor(() => {
    expect(cdp.activeConnections()).toBe(0);
  });
  await clock.reject("The old document has been discarded");
  expect(screen.queryByLabelText("Remote browser input")).toBeNull();
  expect(sentry.reports).toHaveLength(0);
});

test("Cancelling one bitmap decode leaves the live stream ready for the next image", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const { cdp, openPage } = arrangeNativePage(context);
  await openPage();
  await expectStreamingAt("https://example.com");
  const starts = cdp.captures.length;
  const decode = vi
    .spyOn(globalThis, "createImageBitmap")
    .mockRejectedValueOnce(new DOMException("Frame superseded", "AbortError"));
  cdp.frame("AAAA", undefined, 931);
  await waitFor(() => {
    expect(decode).toHaveBeenCalledWith(expect.any(Blob));
  });
  cdp.frame("AAEC", undefined, 987);
  await waitFor(() => {
    expect(screen.getByLabelText("Live browser view")).toHaveAttribute(
      "width",
      "987",
    );
  });
  await expectStreamingAt("https://example.com");
  expect(cdp.captures).toHaveLength(starts);
  expect(sentry.reports).toHaveLength(0);
});

test("A refused image restart recovers on the same connection without reporting a terminal failure", async () => {
  const advance = browserRecoveryClock(context.signal);
  const sentry = context.mocks.sentry();
  initSentry();
  const { cdp, openPage } = arrangeNativePage(context);
  await openPage();
  await expectStreamingAt("https://example.com");
  const starts = () => {
    return cdp.requests.filter((request) => {
      return request.method === "Page.startScreencast";
    });
  };
  const original = starts().at(-1)!;
  cdp.frame("!corrupt");
  await screen.findByText("Reconnecting…");
  cdp.failNext("Page.startScreencast", "Capture temporarily unavailable");
  advance(1000);
  await waitFor(() => {
    expect(starts()).toHaveLength(2);
  });
  expect(screen.getByLabelText("Remote browser input")).toBeDisabled();
  advance(2000);
  await expectStreamingAt("https://example.com");
  expect(starts()).toHaveLength(3);
  expect(starts().at(-1)?.connectionId).toBe(original.connectionId);
  expect(sentry.reports).toHaveLength(0);
});

test("A canvas paint failure is reported once and the next frame uses the same live stream", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const { cdp, openPage } = arrangeNativePage(context);
  await openPage();
  await expectStreamingAt("https://example.com");
  const canvas = screen.getByLabelText<HTMLCanvasElement>("Live browser view");
  const error = new TypeError("Painting failed");
  const starts = cdp.captures.length;
  vi.spyOn(canvas.getContext("2d")!, "drawImage").mockImplementationOnce(() => {
    throw error;
  });
  cdp.frame("AQID", undefined, 947);
  await waitFor(() => {
    expect(sentry.reports).toMatchObject([{ type: "exception", error }]);
  });
  cdp.frame("AAEC", undefined, 968);
  await waitFor(() => {
    expect(canvas).toHaveAttribute("width", "968");
  });
  await expectStreamingAt("https://example.com");
  expect(cdp.captures).toHaveLength(starts);
  expect(sentry.reports).toHaveLength(1);
});

test("A refused screencast restart during resize leaves a failed fit that can be retried", async () => {
  const size = vi
    .spyOn(HTMLCanvasElement.prototype, "getBoundingClientRect")
    .mockReturnValue(new DOMRect(0, 0, 900, 600));
  const { cdp, openPage } = arrangeNativePage(context);
  await openPage();
  await expectStreamingAt("https://example.com");
  await waitFor(() => {
    expect(cdp.viewport).toStrictEqual({ width: 900, height: 600 });
    expect(screen.getByLabelText("Remote browser input")).toBeEnabled();
  });
  cdp.frame("AAEC", cdp.pageSession("example-page"), 900, 47);
  await waitFor(() => {
    expect(screen.getByLabelText("Live browser view")).toHaveAttribute(
      "width",
      "900",
    );
  });
  const opened = cdp.connections();
  cdp.failNext("Page.startScreencast", "Capture restart refused");
  size.mockReturnValue(new DOMRect(0, 0, 720, 480));
  fireEvent.resize(window);
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "The browser action could not be completed",
  );
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.hover(await screen.findByText("Window size"));
  await userEvent.click(await screen.findByText("Fit window to panel"));
  await waitFor(() => {
    expect(cdp.viewport).toStrictEqual({ width: 720, height: 480 });
    expect(screen.queryByRole("alert")).toBeNull();
  });
  await expectStreamingAt("https://example.com");
  expect(cdp.connections()).toBe(opened);
});
