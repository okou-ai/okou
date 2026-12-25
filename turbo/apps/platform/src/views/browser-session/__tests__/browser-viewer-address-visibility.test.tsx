import { browserRecoveryClock } from "../../../__tests__/browser-recovery-clock.ts";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect, vi } from "vitest";
import { queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  arrangeNativePage,
  expectStreamingAt,
} from "./browser-native-page-fixture.ts";
import {
  created,
  documentArrives,
  editingRemote,
  field,
  home,
  input,
  inserted,
  insertText,
  localPair,
  navigateFromEditor,
  openWindow,
  other,
  presentPreview,
  primary,
  replaceDraft,
  selected,
  sibling,
  startCreation,
  tab,
  type Remote,
} from "./browser-viewer-interaction-test-helpers.ts";

const context = testContext();

async function refreshMembership(remote: Remote) {
  const proof = remote.holdNextMembership("example-page");
  remote.duplicate("example-page");
  await proof.received;
  return proof;
}

async function submitAfterAdmission(
  remote: Remote,
  proof: Awaited<ReturnType<typeof refreshMembership>>,
  submitted: string,
) {
  const editor = field();
  await userEvent.keyboard("{Enter}");
  await screen.findByText("The browser is not ready. Try again shortly.");
  expect(editor).toHaveFocus();
  expect(editor).toHaveValue(submitted);
  expect(remote.targets[0]?.url).toBe(home);
  await proof.release();
  await waitFor(() => {
    expect(input()).toBeEnabled();
  });
  expect(remote.targets[0]?.url).toBe(home);
  await userEvent.keyboard("{Enter}");
  await expectStreamingAt("http://" + submitted);
  expect(remote.targets[0]?.url).toBe("http://" + submitted);
}

async function choosePng() {
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.click(await screen.findByText("Image format"));
  await userEvent.click(await screen.findByText("PNG"));
}

test("browser-viewer-interaction-002 The pending proof preserves the draft and insertion point", async () => {
  const remote = await editingRemote(context, "draft.example/path");
  const editor = field();
  editor.setSelectionRange(2, 2);
  const proof = await refreshMembership(remote);
  expect(editor).toHaveFocus();
  expect(editor).toHaveValue("draft.example/path");
  expect(editor.selectionStart).toBe(2);
  await userEvent.keyboard("x");
  expect(editor.selectionStart).toBe(3);
  await submitAfterAdmission(remote, proof, "drxaft.example/path");
});

test("browser-viewer-interaction-003 Deferred membership explains a refused navigation until the next submission", async () => {
  const draft = "native-admission.example/path";
  const remote = await editingRemote(context, draft);
  const proof = await refreshMembership(remote);
  expect(field()).toHaveFocus();
  await submitAfterAdmission(remote, proof, draft);
});

test("browser-viewer-interaction-031 Fallback frame decoding preserves navigation and the sibling page", async () => {
  const s = arrangeNativePage(
    context,
    { nativeBase64: false, targets: [primary, sibling] },
    0,
  );
  await s.openPage();
  await expectStreamingAt(home);
  await replaceDraft("example.test/path");
  await userEvent.keyboard("{Enter}");
  await expectStreamingAt("http://example.test/path");
  expect(s.cdp.targets).toStrictEqual([
    expect.objectContaining({
      targetId: "main",
      url: "http://example.test/path",
    }),
    sibling,
  ]);
});

test("browser-viewer-interaction-005 Escape selects the restored address through a background navigation", async () => {
  const remote = await editingRemote(context, "discarded.example/path");
  await userEvent.keyboard("{Escape}");
  const address = field();
  expect(address).toHaveFocus();
  expect(address).toHaveValue(home);
  expect([address.selectionStart, address.selectionEnd]).toStrictEqual([
    0,
    home.length,
  ]);
  await documentArrives(remote, "example-page", "https://background.example/");
  expect(address).toHaveFocus();
  expect(address).toHaveValue(home);
  await userEvent.click(input());
  expect(address).toHaveValue("https://background.example/");
});

test.each(["032", "034", "035"])(
  "browser-viewer-interaction-%s Editing the caret while a navigation receipt is held preserves the local draft",
  async (id) => {
    const draft = "submitted.example/path";
    const remote = await editingRemote(context, draft);
    const receipt = remote.holdNext("Page.navigate");
    await userEvent.keyboard("{Enter}");
    await receipt.received;
    const address = field();
    if (id === "035") {
      await userEvent.click(screen.getByLabelText("Browser settings"));
      await screen.findByText("Image format");
      await userEvent.keyboard("{Escape}");
      await userEvent.click(address);
    }
    expect(address).toHaveAttribute("aria-busy", "true");
    if (id === "032") {
      await userEvent.keyboard("{Home}{ArrowRight}{ArrowRight}");
    } else {
      address.setSelectionRange(2, 2);
    }
    if (id === "034") {
      fireEvent.compositionStart(address);
    }
    await receipt.release();
    await waitFor(() => {
      return expect(address).toHaveAttribute("aria-busy", "false");
    });
    await waitFor(() => {
      return selected("submitted.example");
    });
    expect(address).toHaveFocus();
    expect(address).toHaveValue(draft);
    expect([address.selectionStart, address.selectionEnd]).toStrictEqual([
      2, 2,
    ]);
    if (id === "034") {
      fireEvent.compositionEnd(address);
    }
    await userEvent.click(input());
    await expectStreamingAt("http://" + draft);
    expect(remote.targets[0]?.url).toBe("http://" + draft);
  },
);

test("browser-viewer-interaction-037 A held receipt rejects the second submit until its alert clears", async () => {
  const remote = await editingRemote(context, "first-choice.example/path");
  const receipt = remote.holdNext("Page.navigate");
  await userEvent.keyboard("{Enter}");
  await receipt.received;
  await replaceDraft("second-choice.example/path");
  await userEvent.keyboard("{Enter}");
  const warning = "A page is still opening. Try again shortly.";
  await screen.findByText(warning);
  expect(remote.targets[0]?.url).toBe("http://first-choice.example/path");
  await receipt.release();
  await waitFor(() => {
    return expect(screen.queryByText(warning)).toBeNull();
  });
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("second-choice.example/path");
  await userEvent.keyboard("{Enter}");
  await expectStreamingAt("http://second-choice.example/path");
  expect(remote.targets[0]?.url).toBe("http://second-choice.example/path");
});

test("browser-viewer-interaction-038 Editing the address clears a blocked-submission alert while navigation stays held", async () => {
  const remote = await editingRemote(context, "first-choice.example/path");
  const receipt = remote.holdNext("Page.navigate");
  await userEvent.keyboard("{Enter}");
  await receipt.received;
  await replaceDraft("second-choice.example/path");
  await userEvent.keyboard("{Enter}");
  const warning = "A page is still opening. Try again shortly.";
  await screen.findByText(warning);
  await userEvent.type(field(), "2");
  expect(screen.queryByText(warning)).toBeNull();
  expect(field()).toHaveValue("second-choice.example/path2");
  await receipt.release();
});

test("browser-viewer-interaction-165 Selecting PNG changes capture and disables Lossless quality", async () => {
  const remote = await openWindow(context);
  const settings = screen.getByLabelText("Browser settings");
  await userEvent.click(settings);
  await userEvent.click(await screen.findByText("Image format"));
  await userEvent.click(await screen.findByText("PNG"));
  await waitFor(() => {
    return expect(remote.captures.at(-1)).toMatchObject({ format: "png" });
  });
  if (!screen.queryByText("Lossless")) {
    await userEvent.click(settings);
  }
  const lossless = await screen.findByText("Lossless");
  expect(lossless.closest('[role="menuitem"]')).toHaveAttribute(
    "aria-disabled",
    "true",
  );
  expect(input()).toBeEnabled();
});

test("browser-viewer-interaction-166 The remote viewport follows the measured 900 by 600 panel", async () => {
  vi.spyOn(
    HTMLCanvasElement.prototype,
    "getBoundingClientRect",
  ).mockReturnValue(new DOMRect(0, 0, 900, 600));
  const session = arrangeNativePage(context);
  expect(session.cdp.viewport).toStrictEqual({ width: 1440, height: 900 });
  await session.openPage();
  await expectStreamingAt(home);
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.hover(await screen.findByText("Window size"));
  const mode = await screen.findByText("Follow panel");
  expect(mode.closest('[role="menuitemradio"]')).toHaveAttribute(
    "aria-checked",
    "true",
  );
  await waitFor(() => {
    expect(session.cdp.viewport).toStrictEqual({ width: 900, height: 600 });
  });
  expect(input()).toBeEnabled();
  expect(field()).toHaveValue(home);
});

test("browser-viewer-interaction-030 Recovery retries the first image on the original blank target", async () => {
  const advance = browserRecoveryClock(context.signal);
  const remote = await openWindow(context);
  const creation = await startCreation(remote);
  const blank = created(remote);
  const first = remote.holdTargetFrames(blank.targetId);
  await creation.release();
  await first.received;
  expect(input()).toBeDisabled();
  first.release("!bad");
  const retry = remote.holdTargetFrames(blank.targetId);
  await screen.findByText("Reconnecting…");
  advance(1000);
  await retry.received;
  expect(input()).toBeDisabled();
  retry.release();
  await expectStreamingAt("");
  expect(screen.queryByText("Reconnecting…")).toBeNull();
  selected("New tab");
  expect(
    queryAllByRoleFast("tab").map((item) => {
      return item.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Example", "New tab"]);
  expect(remote.targets).toStrictEqual([
    primary,
    sibling,
    expect.objectContaining({
      targetId: blank.targetId,
      url: "about:blank",
      windowId: 0,
    }),
  ]);
});

test("browser-viewer-interaction-058 Mailto reaches the selected remote document intact", async () => {
  const uri = "mailto:user@example.com";
  const remote = await editingRemote(context, uri);
  await userEvent.keyboard("{Enter}");
  await waitFor(() => {
    return expect(remote.targets[0]?.url).toBe(uri);
  });
  await expectStreamingAt(uri);
});

test("browser-viewer-interaction-082 Other retains its image while its visible page refreshes", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await localPair(context);
  await userEvent.click(tab("Other"));
  await expectStreamingAt(other);
  const replacement = remote.holdTargetFrames("notes");
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  visibility.changeTo("visible");
  await replacement.received;
  await screen.findByText("Updating view…");
  presentPreview();
  expect(input()).toBeDisabled();
  replacement.release();
  await expectStreamingAt(other);
  selected("Other");
});

test("browser-viewer-interaction-083 Repeated resumes wait for the original stop and the new image", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  const stop = remote.holdNext("Page.stopScreencast");
  visibility.changeTo("hidden");
  await stop.received;
  visibility.changeTo("visible");
  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  await waitFor(presentPreview);
  expect(input()).toBeDisabled();
  const image = remote.holdTargetFrames("main");
  await stop.release();
  await image.received;
  presentPreview();
  expect(input()).toBeDisabled();
  image.release();
  await expectStreamingAt(home);
  await navigateFromEditor(remote, "main", "recovered.example/path");
});

test("browser-viewer-interaction-098 A paused draft only navigates on the second submission", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  const draft = "local-draft.example/path";
  await replaceDraft(draft);
  const image = remote.holdTargetFrames("main");
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  visibility.changeTo("visible");
  await image.received;
  expect(field()).toHaveValue(draft);
  await userEvent.click(field());
  await userEvent.keyboard("{Enter}");
  await screen.findByText("The browser is not ready. Try again shortly.");
  expect(field()).toHaveValue(draft);
  expect(remote.targets[0]?.url).toBe(home);
  image.release();
  await waitFor(() => {
    return expect(input()).toBeEnabled();
  });
  expect(remote.targets[0]?.url).toBe(home);
  await userEvent.keyboard("{Enter}");
  await waitFor(() => {
    return expect(remote.targets[0]?.url).toBe("http://" + draft);
  });
});

test("browser-viewer-interaction-100 A document changed in the background supplies the resumed address", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await localPair(context);
  await userEvent.click(tab("Other"));
  await expectStreamingAt(other);
  const image = remote.holdTargetFrames("notes");
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  const destination = "https://background.example/changed";
  remote.navigate(remote.pageSession("notes"), destination);
  visibility.changeTo("visible");
  await image.received;
  await waitFor(() => {
    return expect(field()).toHaveValue(destination);
  });
  expect(input()).toBeDisabled();
  image.release();
  await expectStreamingAt(destination);
  await navigateFromEditor(
    remote,
    "notes",
    "after-background-navigation.example/ready",
  );
  expect(remote.targets[0]?.url).toBe(home);
});

test("browser-viewer-interaction-101 A second pause before paint retains the multi-tab preview", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await localPair(context);
  const first = remote.holdTargetFrames("main");
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  visibility.changeTo("visible");
  await first.received;
  const stop = remote.holdNext("Page.stopScreencast");
  visibility.changeTo("hidden");
  await stop.received;
  const capture = remote.holdNext("Page.startScreencast");
  const image = remote.holdTargetFrames("main");
  visibility.changeTo("visible");
  await stop.release();
  await capture.received;
  presentPreview();
  expect(input()).toBeDisabled();
  await capture.release();
  await image.received;
  expect(input()).toBeDisabled();
  image.release();
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-084 Resuming after a rejected stop requires a fresh picture", async () => {
  const advance = browserRecoveryClock(context.signal);
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  remote.failNext("Page.stopScreencast", "Stop failed");
  const stop = remote.holdNext("Page.stopScreencast");
  visibility.changeTo("hidden");
  await stop.received;
  const image = remote.holdTargetFrames("main");
  visibility.changeTo("visible");
  await stop.release();
  await screen.findByText("Reconnecting…");
  advance(1000);
  await image.received;
  expect(input()).toBeDisabled();
  image.release();
  await expectStreamingAt(home);
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  visibility.changeTo("visible");
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-099 Resume preserves the preview through fresh membership and paint", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  remote.duplicate("main");
  const prior = remote.holdNextMembership(created(remote).targetId);
  await prior.received;
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  const fresh = remote.holdNextMembership("main");
  const image = remote.holdTargetFrames("main");
  visibility.changeTo("visible");
  await prior.release();
  await fresh.received;
  presentPreview();
  expect(input()).toBeDisabled();
  await fresh.release();
  await image.received;
  presentPreview();
  expect(input()).toBeDisabled();
  image.release();
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-075 Image retry waits for input and capture shutdown", async () => {
  const advance = browserRecoveryClock(context.signal);
  const remote = await openWindow(context);
  const original = remote.holdNext("Input.insertText");
  await userEvent.click(input());
  insertText("typed");
  await original.received;
  const cleanup = remote.holdNext("Page.stopScreencast");
  remote.frame("!corrupt", remote.pageSession("main"));
  await screen.findByText("Reconnecting…");
  await cleanup.received;
  expect(input()).toBeDisabled();
  await original.release();
  expect(input()).toBeDisabled();
  const next = remote.holdTargetFrames("main");
  await cleanup.release();
  advance(1000);
  await next.received;
  expect(input()).toBeDisabled();
  next.release();
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-087 Navigation completion permits PNG after its first capture was rejected", async () => {
  const remote = await openWindow(context);
  const session = remote.pageSession("main");
  remote.event(
    "Page.frameStartedNavigating",
    { frameId: "example-frame" },
    session,
  );
  remote.failNext("Page.startScreencast", "Navigation in progress");
  const failure = remote.holdNext("Page.startScreencast");
  await choosePng();
  await failure.received;
  await failure.release();
  await waitFor(() => {
    expect(input()).toBeDisabled();
  });
  const png = remote.holdTargetFrames("main");
  remote.event(
    "Page.frameStoppedLoading",
    { frameId: "example-frame" },
    session,
  );
  await png.received;
  expect(remote.captures.at(-1)).toMatchObject({ format: "png" });
  expect(input()).toBeDisabled();
  png.release();
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-096 A resumed owner accepts input after interrupted recovery preparation", async () => {
  const advance = browserRecoveryClock(context.signal);
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  const prep = remote.holdNextMembership("main");
  remote.frame("!broken", remote.pageSession("main"));
  await screen.findByText("Reconnecting…");
  advance(1000);
  await prep.received;
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  const replacement = remote.holdTargetFrames("main");
  visibility.changeTo("visible");
  await replacement.received;
  expect(input()).toBeDisabled();
  replacement.release();
  await expectStreamingAt(home);
  await prep.release();
  await userEvent.click(input());
  insertText("recovered");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["recovered"]);
  });
});

test("browser-viewer-interaction-103 Revealing the initially hidden viewer enables Example", async () => {
  const visibility = context.mocks.browser.visibilityState("hidden");
  const session = arrangeNativePage(context);
  await session.openPage();
  expect(input()).toBeDisabled();
  visibility.changeTo("visible");
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-104 The initializing viewer survives a hidden-visible cycle", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const session = arrangeNativePage(context);
  const enabling = session.cdp.holdNext("Page.enable");
  await session.openPage();
  await enabling.received;
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  visibility.changeTo("visible");
  await enabling.release();
  await expectStreamingAt(home);
});

test("browser-viewer-interaction-123 An ordinary Page enable failure disables the viewer", async () => {
  const session = arrangeNativePage(context);
  session.cdp.failNext("Page.enable", "Page not available");
  await session.openPage();
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
});

test("A stale capture reply after returning to a navigating page cannot authorize typing", async () => {
  const documentState = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  const originalSession = remote.pageSession("main");
  const frame = { frameId: "example-frame" };
  remote.event("Page.frameStartedNavigating", frame, originalSession);
  const earlier = remote.holdNext("Page.startScreencast");
  await choosePng();
  await earlier.received;
  const stopped = remote.holdNext("Page.stopScreencast");
  documentState.changeTo("hidden");
  await waitFor(() => {
    expect(input()).toBeDisabled();
  });
  const replacement = remote.holdTargetFrames("main");
  documentState.changeTo("visible");
  await earlier.release();
  remote.event("Page.frameStoppedLoading", frame, originalSession);
  await stopped.received;
  expect(input()).toBeDisabled();
  await stopped.release();
  await replacement.received;
  expect(input()).toBeDisabled();
  replacement.release();
  await expectStreamingAt(home);
  await userEvent.click(input());
  insertText("resume my review");
  await waitFor(() => {
    expect(inserted(remote, "main")).toContain("resume my review");
  });
  expect(remote.pageSession("main")).toBe(originalSession);
});

test("A rejected address can be corrected after the selected target renews its membership", async () => {
  const browser = await editingRemote(context, "///invalid");
  fireEvent.submit(field().form!);
  await screen.findByText(
    "The browser action could not be completed. Check the browser before trying again.",
  );
  const previous = browser.pageSession("example-page");
  const membership = browser.holdNextMembership("example-page");
  browser.duplicate("example-page");
  await membership.received;
  expect(input()).toBeDisabled();
  expect(field()).toHaveValue("///invalid");
  await membership.release();
  await waitFor(() => {
    expect(input()).toBeEnabled();
  });
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("///invalid");
  expect(browser.pageSession("example-page")).toBe(previous);
  expect(browser.targets[0]?.url).toBe(home);
  const corrected = "https://review.example/after-refresh";
  await replaceDraft(corrected);
  fireEvent.submit(field().form!);
  await expectStreamingAt(corrected);
  expect(browser.targets[0]?.url).toBe(corrected);
});

test("browser-viewer-interaction-006 A rejected address survives native detach and attach in the selected window", async () => {
  const remote = await editingRemote(context, "///invalid");
  fireEvent.submit(field().form!);
  await screen.findByRole("alert");
  const target = remote.targets[0]!;
  expect(target.url).toBe(home);
  const originalSession = remote.pageSession(target.targetId);
  const membership = remote.holdNextMembership(target.targetId);
  remote.nativeEvent("tab-detached", target, { oldWindowId: target.windowId });
  remote.event("Target.detachedFromTarget", { sessionId: originalSession });
  remote.nativeEvent("tab-attached", target);
  await membership.received;
  expect(input()).toBeDisabled();
  await membership.release();
  await waitFor(() => {
    return expect(input()).toBeEnabled();
  });
  expect(remote.pageSession(target.targetId)).not.toBe(originalSession);
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("///invalid");
  expect(target.url).toBe(home);
  await replaceDraft("https://correct.example/");
  fireEvent.submit(field().form!);
  await expectStreamingAt("https://correct.example/");
});
