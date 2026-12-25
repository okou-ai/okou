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
  editingRemote,
  field,
  home,
  input,
  inserted,
  insertText,
  localPair,
  navigateFromEditor,
  newTabButton,
  openWindow,
  other,
  presentPreview,
  primary,
  replaceDraft,
  selected,
  sibling,
  tab,
  type Remote,
} from "./browser-viewer-interaction-test-helpers.ts";

const context = testContext();

function ime(phase: "compositionupdate" | "compositionend", data: string) {
  fireEvent(
    input(),
    Object.assign(new Event(phase, { bubbles: true }), { data }),
  );
}

function compose(text: string) {
  fireEvent.compositionStart(input());
  ime("compositionupdate", text);
  fireEvent.input(input(), {
    target: { value: text },
    data: text,
    isComposing: true,
    inputType: "insertCompositionText",
  });
}

function softDelete() {
  fireEvent(
    input(),
    new InputEvent("beforeinput", {
      bubbles: true,
      cancelable: true,
      inputType: "deleteContentBackward",
    }),
  );
}

function backspaces(remote: Remote, target: string) {
  return remote
    .inputForTarget(target)
    .filter((e) => {
      return e.params?.key === "Backspace";
    })
    .map((e) => {
      return e.params?.type;
    });
}

function remoteField(
  type: string,
  extras: Partial<{
    inputMode: string;
    enterKeyHint: string;
    lang: string;
    autoCapitalize: string;
    multiline: boolean;
  }> = {},
) {
  return {
    x: 25,
    y: 30,
    width: 160,
    height: 90,
    offsetX: 0,
    offsetY: 0,
    editing: {
      type,
      multiline: false,
      inputMode: "",
      enterKeyHint: "",
      lang: "en",
      autoCapitalize: "words",
      ...extras,
    },
  };
}

function hints(
  mode: string,
  hint: string,
  lang: string,
  capital: string,
  type = "text",
) {
  const proxy = input();
  expect(proxy).toHaveFocus();
  expect(proxy).toHaveAttribute("type", type);
  expect(proxy).toHaveAttribute("inputmode", mode);
  expect(proxy).toHaveAttribute("enterkeyhint", hint);
  expect(proxy).toHaveAttribute("lang", lang);
  expect(proxy).toHaveAttribute("autocapitalize", capital);
}

const password = remoteField("password", {
  inputMode: "numeric",
  enterKeyHint: "done",
  lang: "ja",
});

async function holdShift(remote: Remote) {
  const keyboard = userEvent.setup();
  await keyboard.click(input());
  await keyboard.keyboard("{Shift>}");
  await waitFor(() => {
    return expect(remote.inputForTarget("main")).toContainEqual(
      expect.objectContaining({
        params: expect.objectContaining({ type: "rawKeyDown", key: "Shift" }),
      }),
    );
  });
  return keyboard;
}

async function sendTo(remote: Remote, target: string, text: string) {
  await userEvent.click(input());
  insertText(text);
  await waitFor(() => {
    return expect(inserted(remote, target)).toContain(text);
  });
  for (const page of remote.targets.filter((page) => {
    return page.targetId !== target;
  })) {
    expect(inserted(remote, page.targetId)).not.toContain(text);
  }
}

async function pickPage(name: string, url: string) {
  await userEvent.click(tab(name));
  await expectStreamingAt(url);
  selected(name);
}

async function returnAfterShiftCleanup(rejectRelease: boolean) {
  const remote = await localPair(context);
  await holdShift(remote);
  if (rejectRelease) {
    remote.failNext("Input.dispatchKeyEvent", "Release refused");
  }
  const key = remote.holdNext("Input.dispatchKeyEvent");
  const capture = remote.holdNext("Page.stopScreencast");
  const retired = remote.holdNextDetach(remote.pageSession("main"));
  await userEvent.click(tab("Other"));
  await Promise.all([key.received, capture.received]);
  await capture.release();
  await key.release();
  await retired.received;
  await retired.release();
  await expectStreamingAt(other);
  await sendTo(remote, "notes", "still here");
  await userEvent.click(tab("Example"));
  return remote;
}

async function separateImages(remote: Remote) {
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.hover(await screen.findByText("Connection mode"));
  await userEvent.click(await screen.findByText("Separate image connection"));
  await expectStreamingAt(home);
  expect(remote.activeConnections()).toBe(2);
}

function removeScopedPage(remote: Remote, id: string) {
  const index = remote.targets.findIndex((t) => {
    return t.targetId === id;
  });
  expect(index).toBeGreaterThanOrEqual(0);
  const [target] = remote.targets.splice(index, 1);
  remote.event("Target.targetDestroyed", { targetId: id });
  remote.nativeEvent("tab-removed", target);
}

test("browser-viewer-interaction-042 A late Other attachment cannot enable the disconnected viewer", async () => {
  const advance = browserRecoveryClock(context.signal);
  const trace = context.mocks.sentry();
  const reopened = context.mocks.deferred<void>();
  let closing = false;
  const session = arrangeNativePage(
    context,
    {
      targets: [primary, { ...sibling, windowId: 0 }],
      onConnecting: () => {
        if (closing) {
          reopened.resolve();
        }
      },
    },
    0,
  );
  await session.openPage();
  await expectStreamingAt(home);
  const remote = session.cdp;
  const attachment = remote.holdNext("Target.attachToTarget", "notes");
  await userEvent.click(tab("Other"));
  await attachment.received;
  selected("Other");
  remote.move("notes", 51);
  await waitFor(() => {
    return expect(
      queryAllByRoleFast("tab").find((t) => {
        return t.getAttribute("aria-label") === "Other";
      }) ?? null,
    ).toBeNull();
  });
  remote.setAutoOpen(false);
  closing = true;
  remote.disconnect({ code: 1006, wasClean: false });
  expect(trace.breadcrumbs).toContainEqual(
    expect.objectContaining({
      category: "browser.connection",
      data: expect.objectContaining({
        source: "native-close",
        cancelled_awaiting_response: 1,
        pending_requests: 0,
      }),
    }),
  );
  advance(1000);
  await reopened.promise;
  await attachment.release();
  await userEvent.type(input(), "x");
  expect(input()).toBeDisabled();
  expect(remote.inputForTarget("notes")).toStrictEqual([]);
});

test("A keydown without a key preserves native deletion and the next key pair", async () => {
  const remote = await openWindow(context);
  const proxy = input();
  await userEvent.click(proxy);
  const missingKey = new KeyboardEvent("keydown", {
    bubbles: true,
    cancelable: true,
    code: "Backspace",
  });
  Object.defineProperty(missingKey, "key", { value: undefined });
  fireEvent(proxy, missingKey);
  softDelete();
  fireEvent.keyUp(proxy, { key: "Backspace", code: "Backspace" });
  await userEvent.keyboard("a");

  const keyEvents = () => {
    return remote.inputForTarget("main").filter(({ method }) => {
      return method === "Input.dispatchKeyEvent";
    });
  };
  await waitFor(() => {
    expect(keyEvents()).toContainEqual(
      expect.objectContaining({
        params: expect.objectContaining({ type: "keyUp", key: "a" }),
      }),
    );
  });
  expect(
    keyEvents().map(({ params }) => {
      return [params?.type, params?.key];
    }),
  ).toStrictEqual([
    ["rawKeyDown", "Backspace"],
    ["keyUp", "Backspace"],
    ["keyDown", "a"],
    ["keyUp", "a"],
  ]);
});

test("browser-viewer-interaction-071 A replaced composition cannot forward Enter or delete to Other", async () => {
  const remote = await localPair(context);
  await userEvent.click(input());
  const preedit = remote.holdNext("Input.imeSetComposition");
  compose("old");
  await preedit.received;
  ime("compositionend", "old");
  fireEvent.submit(input().closest("form")!);
  softDelete();
  await userEvent.click(tab("Other"));
  await expectStreamingAt(other);
  await preedit.release();
  await userEvent.click(input());
  insertText("fresh");
  softDelete();
  await waitFor(() => {
    return expect(backspaces(remote, "notes")).toStrictEqual([
      "rawKeyDown",
      "keyUp",
    ]);
  });
  expect(inserted(remote, "notes")).toStrictEqual(["fresh"]);
  expect(backspaces(remote, "main")).toStrictEqual([]);
  expect(
    remote.inputForTarget("notes").filter((e) => {
      return (
        e.params?.key === "Enter" || e.method === "Input.imeSetComposition"
      );
    }),
  ).toStrictEqual([]);
});

test("browser-viewer-interaction-072 Backward deletion distinguishes preedit from committed text", async () => {
  const remote = await openWindow(context);
  await userEvent.click(input());
  compose("中国");
  fireEvent.input(input(), {
    target: { value: "中" },
    data: null,
    isComposing: true,
    inputType: "deleteContentBackward",
  });
  ime("compositionupdate", "中");
  await waitFor(() => {
    expect(remote.inputForTarget("main")).toContainEqual(
      expect.objectContaining({
        method: "Input.imeSetComposition",
        params: expect.objectContaining({ text: "中" }),
      }),
    );
  });
  expect(input()).toHaveValue("中");
  ime("compositionend", "中");
  softDelete();
  insertText("fresh");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["中", "fresh"]);
  });
  expect(backspaces(remote, "main")).toStrictEqual(["rawKeyDown", "keyUp"]);
});

test("browser-viewer-interaction-073 The IME confirms text while the editing read is outstanding", async () => {
  const remote = await openWindow(context);
  const metadata = remote.holdNext("editing-context");
  await userEvent.click(input());
  await metadata.received;
  compose("中");
  await waitFor(() => {
    return expect(remote.inputForTarget("main")).toContainEqual(
      expect.objectContaining({
        method: "Input.imeSetComposition",
        params: expect.objectContaining({ text: "中" }),
      }),
    );
  });
  ime("compositionend", "中");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["中"]);
  });
  expect(input()).toHaveFocus();
  await metadata.release();
});

test("browser-viewer-interaction-074 Context reset retires old composition at the input boundary", async () => {
  const remote = await openWindow(context);
  await userEvent.click(input());
  compose("old");
  await waitFor(() => {
    return expect(remote.inputForTarget("main")).toContainEqual(
      expect.objectContaining({
        method: "Input.imeSetComposition",
        params: expect.objectContaining({ text: "old" }),
      }),
    );
  });
  remote.event(
    "Runtime.executionContextsCleared",
    undefined,
    remote.pageSession("main"),
  );
  await waitFor(() => {
    return expect(
      screen
        .getByRole("img", { name: "Live browser view" })
        .closest("[data-browser-surface]"),
    ).toHaveFocus();
  });
  ime("compositionend", "old");
  await userEvent.click(input());
  insertText("fresh");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["fresh"]);
  });
});

test("browser-viewer-interaction-059 Remote keyboard hints track the current field outside composition", async () => {
  const remote = await openWindow(context);
  const canvas = screen.getByRole("img", { name: "Live browser view" });
  vi.spyOn(canvas, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 800, 500),
  );
  await userEvent.click(input());
  for (const [type, mode, enter, capital] of [
    ["search", "search", "search", "words"],
    ["email", "email", "enter", "none"],
    ["url", "url", "enter", "none"],
    ["tel", "tel", "enter", "words"],
    ["number", "decimal", "enter", "words"],
    ["textarea", "text", "enter", "words"],
    ["password", "text", "enter", "none"],
    ["search", "search", "search", "words"],
  ] as const) {
    remote.setFocusedEditing(
      remoteField(type, { multiline: type === "textarea" }),
    );
    await userEvent.keyboard("{ArrowRight}");
    await waitFor(() => {
      return hints(
        mode,
        enter,
        "en",
        capital,
        type === "password" ? "password" : "text",
      );
    });
  }
  const previousAnchor = input().style.left;
  remote.setFocusedEditing({ ...password, x: 135 });
  const read = remote.holdNext("editing-context");
  compose("文");
  await read.received;
  await read.release();
  // The updated caret position comes from the same editing-context reply as the hints.
  await waitFor(() => {
    return expect(input().style.left).not.toBe(previousAnchor);
  });
  hints("search", "search", "en", "words");
  ime("compositionend", "文");
  await waitFor(() => {
    return hints("numeric", "done", "ja", "none", "password");
  });
  remote.setFocusedEditing(null);
  await userEvent.keyboard("{ArrowLeft}");
  await waitFor(() => {
    return hints("text", "enter", "", "none");
  });
  expect(input()).toBeEnabled();
});

test("browser-viewer-interaction-060 A tab title update preserves Japanese password composition", async () => {
  const remote = await openWindow(context);
  remote.setFocusedEditing(password);
  await userEvent.click(input());
  await waitFor(() => {
    return hints("numeric", "done", "ja", "none", "password");
  });
  compose("中");
  const target = remote.targets[0]!;
  target.title = "Checkout details";
  remote.nativeEvent("tab-updated", target);
  remote.event("Target.targetInfoChanged", {
    targetInfo: { ...target, type: "page" },
  });
  await waitFor(() => {
    return selected("Checkout details");
  });
  hints("numeric", "done", "ja", "none", "password");
  expect(input()).toBeEnabled();
  expect(input()).toHaveValue("中");
  ime("compositionend", "中");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["中"]);
  });
  hints("numeric", "done", "ja", "none", "password");
});

test("browser-viewer-interaction-066 Failed context read restores defaults and forwards fresh input", async () => {
  const remote = await openWindow(context);
  remote.setFocusedEditing(password);
  await userEvent.click(input());
  await waitFor(() => {
    return hints("numeric", "done", "ja", "none", "password");
  });
  remote.failNext("Runtime.evaluate", "Editing context unavailable");
  await userEvent.keyboard("{ArrowRight}");
  await waitFor(() => {
    return hints("text", "enter", "", "none");
  });
  expect(input()).toBeEnabled();
  insertText("fresh");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["fresh"]);
  });
});

test("browser-viewer-interaction-105 Resumed input commits only the new text", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow(context);
  await userEvent.click(input());
  const previous = remote.holdNext("Input.imeSetComposition");
  compose("旧");
  await previous.received;
  visibility.changeTo("hidden");
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  visibility.changeTo("visible");
  await previous.release();
  await expectStreamingAt(home);
  ime("compositionend", "旧");
  await userEvent.click(input());
  insertText("fresh text");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["fresh text"]);
  });
  presentPreview();
});

test("browser-viewer-interaction-110 The original text error belongs to Example and omits the input", async () => {
  const reports = context.mocks.sentry();
  const remote = await localPair(context);
  await holdShift(remote);
  remote.failNext("Input.insertText", "Insertion rejected");
  const receipt = remote.holdNext("Input.insertText");
  const sensitive = "private fixture text";
  insertText(sensitive);
  await receipt.received;
  await receipt.release();
  await pickPage("Other", other);
  await sendTo(remote, "notes", "another page");
  await userEvent.click(tab("Example"));
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
  expect(reports.reports).toContainEqual(
    expect.objectContaining({
      error: expect.objectContaining({
        request: expect.objectContaining({ method: "Input.insertText" }),
      }),
    }),
  );
  for (const report of reports.reports) {
    expect(JSON.stringify(report)).not.toContain(sensitive);
    const description =
      report.type === "exception" ? String(report.error) : report.message;
    expect(description).not.toContain(sensitive);
  }
});

test("browser-viewer-interaction-113 Unsupported preedit preserves the committed text after returning to Example", async () => {
  const remote = await localPair(context);
  await userEvent.click(input());
  remote.failNext("Input.imeSetComposition", "Preedit unavailable", -32_601);
  const receipt = remote.holdNext("Input.imeSetComposition");
  compose("ni");
  await receipt.received;
  await receipt.release();
  ime("compositionend", "你");
  await waitFor(() => {
    expect(inserted(remote, "main")).toContain("你");
  });
  await pickPage("Other", other);
  await pickPage("Example", home);
  expect(inserted(remote, "main")).toStrictEqual(["你"]);
});

test("browser-viewer-interaction-114 A failed update after a successful preedit fences Example", async () => {
  const journal = context.mocks.sentry();
  const remote = await localPair(context);
  await userEvent.click(input());
  compose("n");
  await waitFor(() => {
    expect(remote.inputForTarget("main")).toContainEqual(
      expect.objectContaining({
        method: "Input.imeSetComposition",
        params: expect.objectContaining({ text: "n" }),
      }),
    );
  });
  remote.failNext("Input.imeSetComposition", "Preedit unavailable", -32_601);
  const receipt = remote.holdNext("Input.imeSetComposition");
  ime("compositionupdate", "ni");
  await receipt.received;
  await receipt.release();
  ime("compositionend", "你");
  await pickPage("Other", other);
  await userEvent.click(tab("Example"));
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
  expect(journal.reports).toContainEqual(
    expect.objectContaining({
      error: expect.objectContaining({
        request: expect.objectContaining({
          method: "Input.imeSetComposition",
          code: -32_601,
        }),
      }),
    }),
  );
});

test("browser-viewer-interaction-136 Japanese preedit and commit resume after held Shift and tab admission", async () => {
  const remote = await localPair(context);
  const keyboard = await holdShift(remote);
  const proof = remote.holdNextMembership("main");
  remote.duplicate("main");
  await proof.received;
  await keyboard.keyboard("{/Shift}");
  await proof.release();
  await expectStreamingAt(home);
  await userEvent.click(input());
  compose("ni");
  await waitFor(() => {
    return expect(remote.inputForTarget("main")).toContainEqual(
      expect.objectContaining({
        method: "Input.imeSetComposition",
        params: expect.objectContaining({ text: "ni" }),
      }),
    );
  });
  ime("compositionend", "你");
  await waitFor(() => {
    return expect(inserted(remote, "main")).toStrictEqual(["你"]);
  });
});

test("browser-viewer-interaction-141 A confirmed release permits navigation on the original page", async () => {
  const remote = await returnAfterShiftCleanup(false);
  await expectStreamingAt(home);
  await navigateFromEditor(remote, "main", "cleanup-proof.example/ready");
  expect(
    remote.targets.find((page) => {
      return page.targetId === "notes";
    })?.url,
  ).toBe(other);
});

test("browser-viewer-interaction-142 A rejected release fences the original page after visiting Other", async () => {
  await returnAfterShiftCleanup(true);
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
});

test("browser-viewer-interaction-147 Detachment alone cannot prove an outstanding original release", async () => {
  const remote = await localPair(context);
  await holdShift(remote);
  const original = [...remote.requests].reverse().find((r) => {
    return r.method === "Page.startScreencast";
  })?.sessionId;
  expect(original).toBe(remote.pageSession("main"));
  const key = remote.holdNext("Input.dispatchKeyEvent");
  await userEvent.click(tab("Other"));
  await key.received;
  remote.event("Target.detachedFromTarget", { sessionId: original });
  await expectStreamingAt(other);
  await sendTo(remote, "notes", "surviving input");
  await userEvent.click(tab("Example"));
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
});

test("browser-viewer-interaction-154 Reconnect restores controls after unsupported membership", async () => {
  const remote = await localPair(context);
  await pickPage("Other", other);
  const lookup = remote.holdNextMembership("main");
  await userEvent.click(tab("Example"));
  await lookup.received;
  await lookup.releaseFailure("Unsupported lookup", -32_601);
  await screen.findByText("Browser view unavailable");
  expect(newTabButton()).toBeDisabled();
  expect(input()).toBeDisabled();
  await userEvent.click(screen.getByText("Reconnect"));
  await expectStreamingAt(home);
  expect(newTabButton()).toBeEnabled();
  expect(remote.connections()).toBe(2);
});

test("browser-viewer-interaction-125 The recovered frames connection keeps Other's input on its new session", async () => {
  const advance = browserRecoveryClock(context.signal);
  const remote = await localPair(context);
  await separateImages(remote);
  const obsolete = remote.holdNextMembership("notes");
  await userEvent.click(tab("Other"));
  await obsolete.received;
  const next = remote.holdTargetFrames("notes");
  remote.disconnect({ code: 1006 }, 1);
  await screen.findByText("Reconnecting…");
  expect(input()).toBeDisabled();
  advance(1000);
  await next.received;
  next.release();
  await expectStreamingAt(other);
  selected("Other");
  const successor = remote.pageSession("notes");
  await sendTo(remote, "notes", "new frame session");
  expect(remote.inputForTarget("notes")).toContainEqual(
    expect.objectContaining({
      sessionId: successor,
      params: expect.objectContaining({ text: "new frame session" }),
    }),
  );
});

test.each([
  ["browser-viewer-interaction-064", "address"],
  ["Control: current read", "remote"],
] as const)(
  "%s A password-context reply reaches the browser while %s has focus",
  async (_case, destination) => {
    const remote = await openWindow(context);
    const delayed = remote.holdNext("editing-context");
    remote.setFocusedEditing(password);
    await userEvent.click(input());
    await delayed.received;
    if (destination === "address") {
      await userEvent.click(field());
      remote.event(
        "Page.navigatedWithinDocument",
        {
          frameId: "example-frame",
          url: home + "/#invoice",
          navigationType: "fragment",
        },
        remote.pageSession("main"),
      );
      await replaceDraft("my-choice.example");
    }
    const read = context.mocks.deferred<void>();
    await delayed.release(undefined, () => {
      if (!read.settled()) {
        read.resolve();
      }
    });
    await read.promise;
    if (destination === "remote") {
      await waitFor(() => {
        return hints("numeric", "done", "ja", "none", "password");
      });
      return;
    }
    expect(field()).toHaveFocus();
    expect(field()).toHaveValue("my-choice.example");
    expect(input()).toHaveAttribute("type", "text");
    expect(input()).not.toHaveAttribute("inputmode", "numeric");
    expect(input()).not.toHaveAttribute("enterkeyhint", "done");
  },
);

test("browser-viewer-interaction-045 the original tab receives its key release before detachment during bridge recovery", async () => {
  const advance = browserRecoveryClock(context.signal);
  const remote = await openWindow(context);
  const original = remote.pageSession(primary.targetId);
  await holdShift(remote);
  const key = remote.holdNext("Input.dispatchKeyEvent");
  const binding = remote.holdNext("Runtime.removeBinding");
  remote.resetWorker();
  await Promise.all([key.received, binding.received]);
  await screen.findByText("Reconnecting…");
  await waitFor(() => {
    return expect(remote.detached).toContain(original);
  });
  const order = remote.requests.flatMap((event) => {
    if (event.sessionId === original && event.params?.key === "Shift") {
      return [event.params.type];
    }
    if (
      event.method === "Target.detachFromTarget" &&
      event.params?.sessionId === original
    ) {
      return ["detach"];
    }
    return [];
  });
  expect(order).toStrictEqual(["rawKeyDown", "keyUp", "detach"]);
  advance(1000);
  await expectStreamingAt(home);
  expect(remote.targets).toStrictEqual([primary, sibling]);
  await sendTo(remote, primary.targetId, "restored");
});

test("browser-viewer-interaction-133 Closing a pending selection preserves the explicitly chosen final page through a late native read", async () => {
  const finalPage = {
    targetId: "final",
    title: "Last",
    url: "https://last.example/",
    windowId: 0,
  };
  const remote = await openWindow(context, 0, [
    primary,
    { ...sibling, windowId: 0 },
    finalPage,
  ]);
  const membership = remote.holdNextMembership("notes");
  await userEvent.click(tab("Other"));
  await membership.received;
  expect(input()).toBeDisabled();
  const proof = remote.holdNextNative("getWindow");
  await membership.releaseFailure();
  await proof.received;
  const index = remote.targets.findIndex((target) => {
    return target.targetId === "notes";
  });
  const [removed] = remote.targets.splice(index, 1);
  remote.event("Target.targetDestroyed", { targetId: removed!.targetId });
  remote.nativeEvent("tab-removed", removed);
  await waitFor(() => {
    return expect(tab("Last")).not.toHaveAttribute("aria-disabled", "true");
  });
  await userEvent.click(tab("Last"));
  await expectStreamingAt(finalPage.url);
  await proof.release();
  selected("Last");
  expect(newTabButton()).toBeEnabled();
  await sendTo(remote, "final", "final choice");
  await navigateFromEditor(remote, "final", "follow.example/path");
});

test("browser-viewer-interaction-148 Destruction during membership admits only the surviving scoped tab", async () => {
  const survivor = { ...sibling, windowId: 0 };
  const foreign = {
    targetId: "foreign",
    title: "Foreign",
    url: "https://foreign.example/",
    windowId: 29,
  };
  const peer = await openWindow(context, 0, [primary, survivor, foreign]);
  const membership = peer.holdNextMembership(primary.targetId);
  peer.nativeEvent("tab-attached", primary);
  await membership.received;
  removeScopedPage(peer, primary.targetId);
  let read = false;
  await membership.releaseFailure("Missing selected page", -32_000, () => {
    read = true;
  });
  await expectStreamingAt(survivor.url);
  selected(survivor.title);
  expect(
    screen.queryByLabelText("Foreign", { selector: '[role="tab"]' }),
  ).toBeNull();
  expect(
    screen.queryByLabelText(primary.title, { selector: '[role="tab"]' }),
  ).toBeNull();
  await navigateFromEditor(peer, survivor.targetId, "survivor.example/ready");
  expect(
    peer.targets.find((t) => {
      return t.targetId === foreign.targetId;
    })?.url,
  ).toBe(foreign.url);
  expect(read).toBeTruthy();
});

test.each([
  ["155", "destroy first"],
  ["155", "confirm first"],
  ["158", "fail first"],
] as const)(
  "browser-viewer-interaction-%s preserves the newer selection with %s",
  async (_id, order) => {
    const peer = await localPair(context);
    const membership = peer.holdNextMembership(primary.targetId);
    peer.nativeEvent("tab-removed", undefined, {
      tabId: 1,
      windowId: primary.windowId,
    });
    await membership.received;
    if (order === "fail first") {
      peer.failNext("Target.getTargets", "Inventory temporarily unavailable");
    }
    const confirmation = peer.holdNext("Target.getTargets");
    await membership.releaseFailure("No target with given id found");
    const healthyReply = {
      result: {
        targetInfos: expect.arrayContaining([
          expect.objectContaining({ targetId: sibling.targetId }),
        ]),
      },
    };
    const expectedReceipt =
      order === "fail first"
        ? { error: { message: "Inventory temporarily unavailable" } }
        : healthyReply;
    const response: unknown = JSON.parse(await confirmation.received);
    expect(response).toMatchObject(expectedReceipt);
    if (order === "destroy first") {
      removeScopedPage(peer, primary.targetId);
    }
    await userEvent.click(tab("Other"));
    await waitFor(() => {
      return selected("Other");
    });
    const consumed = context.mocks.deferred<void>();
    await confirmation.release(undefined, () => {
      if (!consumed.settled()) {
        consumed.resolve();
      }
    });
    await consumed.promise;
    if (order !== "destroy first") {
      removeScopedPage(peer, primary.targetId);
    }
    await expectStreamingAt(other);
    selected("Other");
    expect(
      screen.queryByLabelText(primary.title, { selector: '[role="tab"]' }),
    ).toBeNull();
    await sendTo(peer, sibling.targetId, "after confirmation");
  },
);

test("IME Enter confirmation in the address field is prevented and leaves the page in place", async () => {
  const remote = await editingRemote(context, "https://draft.example/");
  expect(
    fireEvent.keyDown(field(), {
      key: "Enter",
      ctrlKey: true,
      isComposing: true,
    }),
  ).toBeFalsy();
  expect(
    fireEvent.keyDown(field(), { key: "Enter", keyCode: 229 }),
  ).toBeFalsy();
  expect(field()).toHaveValue("https://draft.example/");
  expect(remote.targets[0]?.url).toBe(home);
});
