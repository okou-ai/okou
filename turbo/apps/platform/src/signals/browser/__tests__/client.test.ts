import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { object, string } from "zod";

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
