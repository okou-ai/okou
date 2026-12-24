import { browserRecoveryClock } from "../../../__tests__/browser-recovery-clock.ts";
import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect, vi } from "vitest";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  arrangeNativePage,
  expectStreamingAt,
} from "./browser-native-page-fixture.ts";
import {
  click,
  fill,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";

const context = testContext();
const home = "https://example.com";
const other = "https://other.example.com";
const primary = Object.freeze({
  targetId: "main",
  title: "Example",
  url: home,
  windowId: 0,
});
const sibling = Object.freeze({
  targetId: "notes",
  title: "Other",
  url: other,
  windowId: 1,
});
function field() {
  return screen.getByRole<HTMLInputElement>("textbox", { name: "Address" });
}
function input() {
  return screen.getByLabelText("Remote browser input");
}
function tab(label: string) {
  const result = queryAllByRoleFast("tab").find((el) => {
    return el.getAttribute("aria-label") === label;
  });
  if (!result) {
    throw new Error("Missing browser tab " + label);
  }
  return result;
}
async function replaceDraft(value: string) {
  const editor = field();
  await fill(editor, value);
  expect(editor).toHaveValue(value);
}
async function editingRemote(draft: string) {
  const session = arrangeNativePage(context);
  await session.openPage();
  await expectStreamingAt(home);
  await replaceDraft(draft);
  return session.cdp;
}
type Remote = Awaited<ReturnType<typeof editingRemote>>;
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
test("browser-viewer-interaction-002 The pending proof preserves the draft and insertion point", async () => {
  const remote = await editingRemote("draft.example/path");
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
  const remote = await editingRemote(draft);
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

test("browser-viewer-interaction-038 A tab admitted from a different window leaves Example selected", async () => {
  const s = arrangeNativePage(context, { targets: [primary, sibling] }, 0);
  await s.openPage();
  await expectStreamingAt(home);
  const proof = s.cdp.holdNextMembership("main");
  s.cdp.move("notes", 0);
  await proof.received;
  await waitFor(() => {
    return expect(input()).toBeDisabled();
  });
  expect(tab("Example")).toHaveAttribute("aria-selected", "true");
  await proof.release();
  await expectStreamingAt(home);
  await waitFor(() => {
    return expect(tab("Other")).toHaveAttribute("aria-selected", "false");
  });
  expect(tab("Example")).toHaveAttribute("aria-selected", "true");
});

test("browser-viewer-interaction-015 Closing the only local tab creates a navigable blank replacement", async () => {
  const s = arrangeNativePage(context, { targets: [primary, sibling] }, 0);
  await s.openPage();
  await expectStreamingAt(home);
  await userEvent.click(screen.getByLabelText("Close Example"));
  await expectStreamingAt("");
  expect(tab("New tab")).toHaveAttribute("aria-selected", "true");
  expect(s.cdp.targets).toStrictEqual([
    sibling,
    expect.objectContaining({ windowId: 0, url: "about:blank" }),
  ]);
  const url = "https://continued.example.com/ready";
  await replaceDraft(url);
  await userEvent.keyboard("{Enter}");
  await expectStreamingAt(url);
  expect(s.cdp.targets).toStrictEqual([
    sibling,
    expect.objectContaining({ windowId: 0, url }),
  ]);
});

async function selectBeforeFirstFrame(name: string, url: string) {
  const s = arrangeNativePage(
    context,
    {
      targets: [
        primary,
        {
          targetId: "waiting",
          title: name === "New tab" ? "about:blank" : name,
          url,
          windowId: 0,
        },
      ],
    },
    0,
  );
  await s.openPage();
  await expectStreamingAt(home);
  const frame = s.cdp.holdTargetFrames("waiting");
  await userEvent.click(tab(name));
  await frame.received;
  expect(input()).toBeDisabled();
  expect(tab(name)).toHaveAttribute("aria-selected", "true");
  return { frame, remote: s.cdp };
}
test("browser-viewer-interaction-021 The blank tab covers Example before its first image", async () => {
  const { frame, remote } = await selectBeforeFirstFrame(
    "New tab",
    "about:blank",
  );
  expect(screen.getByText("Nothing open yet")).toBeVisible();
  frame.release();
  await expectStreamingAt("");
  const dest = "https://new.example.com/page";
  await replaceDraft(dest);
  await userEvent.keyboard("{Enter}");
  await expectStreamingAt(dest);
  expect(screen.queryByText("Nothing open yet")).toBeNull();
  expect(remote.targets[1]?.url).toBe(dest);
});
test("browser-viewer-interaction-028 Other is selected before its first frame enables browser actions", async () => {
  const { frame } = await selectBeforeFirstFrame("Other", other);
  expect(screen.getByLabelText("New tab")).toBeDisabled();
  expect(field()).toBeEnabled();
  frame.release();
  await expectStreamingAt(other);
  expect(screen.getByLabelText("New tab")).toBeEnabled();
});

async function openWindow(
  windowId = 0,
  targets: NonNullable<
    NonNullable<Parameters<typeof arrangeNativePage>[1]>["targets"]
  > = [primary, sibling],
) {
  const fixture = arrangeNativePage(context, { targets }, windowId);
  await fixture.openPage();
  const first = targets.find((page) => {
    return page.windowId === windowId;
  });
  if (first) {
    await expectStreamingAt(first.url);
  } else {
    await screen.findByText("No tabs open");
  }
  return fixture.cdp;
}

function newTabButton() {
  return screen.getByLabelText("New tab", {
    selector: "button[data-browser-new-tab]",
  });
}
function selected(label: string) {
  expect(tab(label)).toHaveAttribute("aria-selected", "true");
}
function created(remote: Remote) {
  const page = remote.targets.find((target) => {
    return target.targetId.startsWith("created-");
  });
  if (!page) {
    throw new Error("No created remote page");
  }
  return page;
}
async function startCreation(remote: Remote) {
  const receipt = remote.holdNextNative("createTab");
  await userEvent.click(newTabButton());
  await receipt.received;
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("");
  return receipt;
}
async function failMovedCreation(
  remote: Remote,
  receipt: Awaited<ReturnType<typeof startCreation>>,
) {
  remote.move(created(remote).targetId, 42);
  await receipt.release();
  await screen.findByText(
    "The browser action could not be completed. Check the browser before trying again.",
  );
  await waitFor(() => {
    selected("Example");
    expect(input()).toBeEnabled();
  });
  expect(
    remote.targets.find((t) => {
      return t.targetId === primary.targetId;
    })?.url,
  ).toBe(home);
}
async function navigateFromEditor(
  remote: Remote,
  targetId: string,
  draft: string,
) {
  await replaceDraft(draft);
  await userEvent.keyboard("{Enter}");
  const url = "http://" + draft;
  await waitFor(() => {
    return selected(new URL(url).hostname);
  });
  expect(
    remote.targets.find((page) => {
      return page.targetId === targetId;
    })?.url,
  ).toBe(url);
}
async function documentArrives(remote: Remote, targetId: string, url: string) {
  remote.navigate(remote.pageSession(targetId), url);
  await waitFor(() => {
    return selected(new URL(url).hostname);
  });
}

test("browser-viewer-interaction-005 Escape selects the restored address through a background navigation", async () => {
  const remote = await editingRemote("discarded.example/path");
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

test("browser-viewer-interaction-008 The focused empty editor survives a moved creation", async () => {
  const remote = await openWindow();
  const receipt = await startCreation(remote);
  await userEvent.click(field());
  await failMovedCreation(remote, receipt);
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("");
  await userEvent.click(input());
  await navigateFromEditor(remote, "main", "after-failure.example/path");
});

test("browser-viewer-interaction-011 Escape from a failed creation lets the user address Example again", async () => {
  const remote = await openWindow();
  const receipt = await startCreation(remote);
  await replaceDraft("retained.example/path");
  await failMovedCreation(remote, receipt);
  await userEvent.keyboard("{Enter}");
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("retained.example/path");
  expect(
    remote.targets.find((t) => {
      return t.targetId === "main";
    })?.url,
  ).toBe(home);
  await userEvent.keyboard("{Escape}");
  expect(field()).toHaveValue(home);
  await navigateFromEditor(remote, "main", "chosen.example/path");
});

test("browser-viewer-interaction-012 A failed draft cannot navigate the first subsequently admitted tab", async () => {
  const remote = await openWindow(0, [sibling]);
  const receipt = await startCreation(remote);
  await replaceDraft("failed-intent.example/path");
  remote.move(created(remote).targetId, 42);
  await receipt.release();
  await screen.findByText(
    "The browser action could not be completed. Check the browser before trying again.",
  );
  await screen.findByText("No tabs open");
  remote.move("notes", 0);
  await waitFor(() => {
    selected("Other");
    expect(input()).toBeEnabled();
  });
  expect(field()).toHaveValue("failed-intent.example/path");
  expect(field()).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  expect(
    remote.targets.find((t) => {
      return t.targetId === "notes";
    })?.url,
  ).toBe(other);
  expect(field()).toHaveValue("failed-intent.example/path");
  await userEvent.keyboard("{Escape}");
  expect(field()).toHaveValue(other);
});

test.each([
  ["013", 0, primary],
  ["014", 1, sibling],
] as const)(
  "browser-viewer-interaction-%s An early address stays with the new blank in window %i",
  async (_id, owner, original) => {
    const remote = await openWindow(owner);
    const receipt = await startCreation(remote);
    const copy = created(remote);
    const firstFrame = remote.holdTargetFrames(copy.targetId);
    await replaceDraft("draft.example/path");
    await userEvent.keyboard("{Enter}");
    await screen.findByText("The browser is not ready. Try again shortly.");
    expect(field()).toHaveValue("draft.example/path");
    await receipt.release();
    await firstFrame.received;
    firstFrame.release();
    await waitFor(() => {
      selected("New tab");
      expect(input()).toBeEnabled();
    });
    expect(field()).toHaveValue("draft.example/path");
    expect(copy).toMatchObject({ url: "about:blank", windowId: owner });
    await userEvent.click(screen.getByLabelText("Close New tab"));
    await waitFor(() => {
      selected(original.title);
      expect(input()).toBeEnabled();
    });
    expect(remote.targets).toStrictEqual([primary, sibling]);
  },
);

test("browser-viewer-interaction-018 The last page stays open until its replacement navigation finishes", async () => {
  const remote = await openWindow();
  const preparation = remote.holdNext("Page.navigate");
  await userEvent.click(screen.getByLabelText("Close Example"));
  await preparation.received;
  expect(screen.getByLabelText("Close Example")).toBeDisabled();
  expect(remote.targets).toContainEqual(primary);
  await preparation.release();
  await expectStreamingAt("");
  selected("New tab");
  expect(remote.targets).toStrictEqual([
    sibling,
    expect.objectContaining({ url: "about:blank", windowId: 0 }),
  ]);
});
test("browser-viewer-interaction-022 Selecting Other during creation preserves its focused draft", async () => {
  const remote = await openWindow(0, [primary, { ...sibling, windowId: 0 }]);
  const receipt = await startCreation(remote);
  const id = created(remote).targetId;
  await userEvent.click(tab("Other"));
  await expectStreamingAt(other);
  await replaceDraft("later-choice.example/draft");
  await receipt.release();
  await waitFor(() => {
    return expect(
      remote.targets.some((t) => {
        return t.targetId === id;
      }),
    ).toBeFalsy();
  });
  selected("Other");
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("later-choice.example/draft");
  expect(screen.queryByText("Browser view unavailable")).toBeNull();
});
test("browser-viewer-interaction-023 Dismissing settings keeps its focus when the first new-tab frame arrives", async () => {
  const remote = await openWindow();
  const receipt = await startCreation(remote);
  const frame = remote.holdTargetFrames(created(remote).targetId);
  const settings = screen.getByLabelText("Browser settings");
  await userEvent.click(settings);
  await screen.findByText("Image format");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(settings).toHaveFocus();
  });
  await receipt.release();
  await frame.received;
  frame.release();
  await expectStreamingAt("");
  selected("New tab");
  expect(settings).toHaveFocus();
  expect(newTabButton()).toBeEnabled();
});
test.each([
  ["026", false],
  ["027", true],
] as const)(
  "browser-viewer-interaction-%s Focused new-tab address tracks documents according to user interaction (%s)",
  async (_id, touched) => {
    const remote = await openWindow();
    const receipt = await startCreation(remote);
    const id = created(remote).targetId;
    if (touched) {
      await userEvent.click(field());
    }
    await receipt.release();
    await expectStreamingAt("");
    selected("New tab");
    for (const url of ["https://first.example/", "https://second.example/"]) {
      await documentArrives(remote, id, url);
      expect(field()).toHaveFocus();
      expect(field()).toHaveValue(touched ? "" : url);
    }
    await userEvent.click(input());
    expect(field()).toHaveValue("https://second.example/");
  },
);
test.each(["032", "034", "035"])(
  "browser-viewer-interaction-%s Editing the caret while a navigation receipt is held preserves the local draft",
  async (id) => {
    const draft = "submitted.example/path";
    const remote = await editingRemote(draft);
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
  const remote = await editingRemote("first-choice.example/path");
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
  const remote = await editingRemote("first-choice.example/path");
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
test("browser-viewer-interaction-043 The first tab belongs to the empty assigned window", async () => {
  const remote = await openWindow(0, [sibling]);
  await userEvent.click(newTabButton());
  await expectStreamingAt("");
  selected("New tab");
  expect(field()).toHaveFocus();
  expect(remote.targets).toStrictEqual([
    sibling,
    expect.objectContaining({ url: "about:blank", windowId: 0 }),
  ]);
});
test("browser-viewer-interaction-165 Selecting PNG changes capture and disables Lossless quality", async () => {
  const remote = await openWindow();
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
async function writeToReplacement(
  remote: Remote,
  abandoned: string,
  text: string,
) {
  await expectStreamingAt("");
  const replacement = remote.targets.find((t) => {
    return t.targetId !== abandoned && t.windowId === 0;
  });
  if (!replacement || replacement.url !== "about:blank") {
    throw new Error("Missing prepared blank");
  }
  const active = queryAllByRoleFast("tab").filter((page) => {
    return page.getAttribute("aria-selected") === "true";
  });
  expect(active).toHaveLength(1);
  expect(active[0]).toHaveAttribute("aria-label", "New tab");
  expect(active[0]).toHaveAttribute(
    "data-browser-tab-id",
    replacement.targetId,
  );
  await sendTo(remote, replacement.targetId, text);
  return replacement;
}
test("browser-viewer-interaction-017 Closing two established tabs never adopts the abandoned creation", async () => {
  const remote = await openWindow();
  const outstanding = await startCreation(remote);
  const abandoned = created(remote).targetId;
  await userEvent.click(screen.getByLabelText("Close Example"));
  const replacement = await writeToReplacement(remote, abandoned, "first");
  expect(remote.targets).not.toContainEqual(
    expect.objectContaining({ targetId: primary.targetId }),
  );
  await userEvent.click(
    screen.getByLabelText("Close New tab", {
      selector: `[data-close-target="${replacement.targetId}"]`,
    }),
  );
  await waitFor(() => {
    expect(remote.targets).not.toContain(replacement);
  });
  await writeToReplacement(remote, abandoned, "second");
  await outstanding.release();
  await waitFor(() => {
    return expect(remote.targets).toStrictEqual([
      sibling,
      expect.objectContaining({ url: "about:blank", windowId: 0 }),
    ]);
  });
  expect(
    remote.targets.some((t) => {
      return t.targetId === abandoned;
    }),
  ).toBeFalsy();
  await expectStreamingAt("");
  selected("New tab");
});
async function holdBothCloses() {
  const remote = await openWindow(0, [primary, { ...sibling, windowId: 0 }]);
  const main = remote.holdNextMembership("main");
  const notes = remote.holdNextMembership("notes");
  const first = remote.holdClose("main");
  await userEvent.click(screen.getByLabelText("Close Example"));
  await main.received;
  const second = remote.holdClose("notes");
  await userEvent.click(screen.getByLabelText("Close Other"));
  await notes.received;
  await main.release();
  await first.received;
  await notes.release();
  await second.received;
  expect(remote.targets).toStrictEqual(
    expect.arrayContaining([
      primary,
      { ...sibling, windowId: 0 },
      expect.objectContaining({ url: "about:blank", windowId: 0 }),
    ]),
  );
  return { remote, first, second };
}
test("browser-viewer-interaction-019 Concurrent closes leave one usable blank in the original window", async () => {
  const { remote, first, second } = await holdBothCloses();
  await second.release();
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
  expect(input()).toBeDisabled();
  await first.release();
  await expectStreamingAt("");
  selected("New tab");
  expect(remote.targets).toStrictEqual([
    expect.objectContaining({ windowId: 0, url: "about:blank" }),
  ]);
});
test("The prepared blank takes input while the second close is still in flight", async () => {
  const { remote, first, second } = await holdBothCloses();
  const blank = created(remote);
  await first.release();
  await expectStreamingAt("");
  selected("New tab");
  await sendTo(remote, blank.targetId, "between closes");
  await second.release();
  await waitFor(() => {
    expect(remote.targets).toStrictEqual([blank]);
  });
  await expectStreamingAt("");
  selected("New tab");
});
async function openThreeTabs() {
  const errors = context.mocks.sentry();
  const notes = { ...sibling, windowId: 0 };
  const third = { ...notes, targetId: "third", title: "Third" };
  const remote = await openWindow(0, [primary, notes, third]);
  initSentry();
  return { errors, remote, notes, third };
}
test("Closing the middle tab during a window refresh keeps its right neighbor", async () => {
  const { errors, remote, notes, third } = await openThreeTabs();
  await pickPage(notes.title, notes.url);
  const close = remote.holdClose(notes.targetId);
  click(screen.getByLabelText("Close Other"));
  await close.received;
  const refresh = remote.holdNextNative("getWindow");
  remote.duplicate(primary.targetId);
  await refresh.received;
  await act(async () => {
    await close.release();
  });
  await refresh.release();
  await expectStreamingAt(third.url);
  selected(third.title);
  await sendTo(remote, third.targetId, "after refresh");
  expect(errors.reports).toStrictEqual([]);
});
test("Closing three tabs together can prepare a blank while the first two disappear", async () => {
  const { errors, remote, notes, third } = await openThreeTabs();
  const checks: ReturnType<Remote["holdNextMembership"]>[] = [];
  for (const page of [primary, notes, third]) {
    const check = remote.holdNextMembership(page.targetId);
    click(screen.getByLabelText("Close " + page.title));
    await check.received;
    checks.push(check);
  }
  await act(async () => {
    for (const check of checks) {
      await check.release();
    }
  });
  await expectStreamingAt("");
  selected("New tab");
  expect(remote.targets).toStrictEqual([
    expect.objectContaining({ windowId: 0, url: "about:blank" }),
  ]);
  expect(errors.reports).toStrictEqual([]);
});
test("Closing three tabs together leaves one blank when their window checks overlap", async () => {
  const { errors, remote } = await openThreeTabs();
  const mainCheck = remote.holdNextMembership("main");
  const notesCheck = remote.holdNextMembership("notes");
  click(screen.getByLabelText("Close Example"));
  await mainCheck.received;
  click(screen.getByLabelText("Close Other"));
  await notesCheck.received;
  const last = remote.holdClose("third");
  click(screen.getByLabelText("Close Third"));
  await last.received;
  const blank = created(remote);
  await act(async () => {
    await mainCheck.release();
    await last.release();
    await notesCheck.release();
  });
  await expectStreamingAt("");
  selected("New tab");
  expect(remote.targets).toStrictEqual([blank]);
  expect(errors.reports).toStrictEqual([]);
});
test.each(["New tab", "Close Example"] as const)(
  "Resuming while the cancelled %s cleans up its marked tab keeps Example usable",
  async (action) => {
    const errors = context.mocks.sentry();
    initSentry();
    const { remote, receipt, visibility } = await pauseBeforeReceipt(action);
    visibility.changeTo("visible");
    await act(async () => {
      await receipt.release();
    });
    await waitFor(() => {
      selected("Example");
      expect(input()).toBeEnabled();
      expect(newTabButton()).toBeEnabled();
      expect(screen.getByLabelText("Close Example")).toBeEnabled();
    });
    expect(remote.targets).toStrictEqual([primary, sibling]);
    expect(errors.reports).toStrictEqual([]);
  },
);
async function pauseBeforeReceipt(action: "New tab" | "Close Example") {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow();
  const receipt = remote.holdNextNative("createTab");
  await userEvent.click(
    action === "New tab" ? newTabButton() : screen.getByLabelText(action),
  );
  await receipt.received;
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  return { remote, receipt, visibility };
}
async function resumeBeforeReceipt(action: "New tab" | "Close Example") {
  const { remote, receipt, visibility } = await pauseBeforeReceipt(action);
  visibility.changeTo("visible");
  await expectStreamingAt(home);
  return { remote, receipt };
}
async function openReport(remote: Remote, url = "https://report.example.com") {
  const report = { ...primary, targetId: "report", title: "Report", url };
  remote.targets.push(report);
  remote.event("Target.targetCreated", {
    targetInfo: { ...report, type: "page" },
  });
  remote.nativeEvent("tab-created", report);
  await screen.findByLabelText("Close Report");
  return report;
}
test("A cancelled replacement cannot take input before its native receipt arrives", async () => {
  const { remote, receipt } = await resumeBeforeReceipt("Close Example");
  const temporary = tab("New tab");
  await userEvent.click(temporary);
  selected("Example");
  expect(temporary).toHaveAttribute("aria-disabled", "true");
  expect(screen.getByLabelText("Close New tab")).toBeEnabled();
  await sendTo(remote, "main", "still on Example");
  await receipt.release();
  await waitFor(() => {
    expect(remote.targets).toStrictEqual([primary, sibling]);
  });
  await expectStreamingAt(home);
});
test.each(["New tab", "Close Example"] as const)(
  "A separate page opened in Chrome takes input while the cancelled %s awaits its receipt",
  async (action) => {
    const { remote, receipt } = await resumeBeforeReceipt(action);
    const report = await openReport(remote);
    await pickPage(report.title, report.url);
    await sendTo(remote, report.targetId, "independent");
    expect(tab("New tab")).toHaveAttribute("aria-disabled", "true");
    await receipt.release();
    await waitFor(() => {
      expect(remote.targets).toStrictEqual([primary, sibling, report]);
    });
    selected(report.title);
  },
);
test("Closing Example keeps the independent page without opening another blank", async () => {
  const { remote, receipt } = await resumeBeforeReceipt("New tab");
  const report = await openReport(remote);
  click(screen.getByLabelText("Close Example"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Example")).toBeNull();
  });
  await receipt.release();
  await waitFor(() => {
    expect(remote.targets).toStrictEqual([sibling, report]);
  });
  await expectStreamingAt(report.url);
});
test("A duplicated creation marker keeps both candidates unavailable until cleanup", async () => {
  const { remote, receipt } = await resumeBeforeReceipt("Close Example");
  const copy = await openReport(remote, created(remote).url);
  expect(tab("New tab")).toHaveAttribute("aria-disabled", "true");
  expect(tab(copy.title)).toHaveAttribute("aria-disabled", "true");
  await receipt.release();
  await waitFor(() => {
    expect(tab(copy.title)).toHaveAttribute("aria-disabled", "false");
  });
  expect(remote.targets).toStrictEqual([primary, sibling, copy]);
});
test("Example accepts input on resume before the cancelled New tab receipt arrives", async () => {
  const { remote, receipt } = await resumeBeforeReceipt("New tab");
  await sendTo(remote, "main", "resumed");
  await receipt.release();
  await waitFor(() => {
    expect(remote.targets).toStrictEqual([primary, sibling]);
  });
  selected("Example");
});
test.each(["New tab", "Close Example"] as const)(
  "A page navigated elsewhere becomes usable when Example is gone and the cancelled %s settles",
  async (action) => {
    const { remote, receipt, visibility } = await pauseBeforeReceipt(action);
    const page = created(remote);
    await act(() => {
      page.title = "Report";
      page.url = other;
      remote.event("Target.targetInfoChanged", {
        targetInfo: { ...page, type: "page" },
      });
      remote.nativeEvent("tab-updated", page);
      remote.event("Target.targetDestroyed", { targetId: primary.targetId });
      remote.nativeEvent("tab-removed", primary);
    });
    visibility.changeTo("visible");
    await screen.findByLabelText("Close Report");
    expect(input()).toBeDisabled();
    await receipt.release();
    await expectStreamingAt(other);
    selected("Report");
    await sendTo(remote, page.targetId, "report");
  },
);
test("Closing Example elsewhere while its replacement navigates leaves the new tab usable", async () => {
  const errors = context.mocks.sentry();
  const remote = await openWindow(0, [primary]);
  initSentry();
  const navigation = remote.holdNext("Page.navigate");
  click(screen.getByLabelText("Close Example"));
  await navigation.received;
  const blank = created(remote);
  await act(() => {
    remote.event("Target.targetDestroyed", { targetId: primary.targetId });
    remote.nativeEvent("tab-removed", primary);
  });
  await act(async () => {
    await navigation.release();
  });
  await expectStreamingAt("");
  selected("New tab");
  expect(remote.targets).toStrictEqual([blank]);
  expect(errors.reports).toStrictEqual([]);
});
async function closeOtherBeforeExampleIsVerified(remote: Remote) {
  const proof = remote.holdNextMembership("main");
  click(screen.getByLabelText("Close Example"));
  await proof.received;
  const second = remote.holdClose("notes");
  click(screen.getByLabelText("Close Other"));
  await second.received;
  return { proof, second };
}
test("Example stays open when Other is already closing and its replacement disappears", async () => {
  const remote = await localPair();
  const { proof, second } = await closeOtherBeforeExampleIsVerified(remote);
  const blank = created(remote);
  await act(async () => {
    remote.event("Target.targetDestroyed", { targetId: blank.targetId });
    await proof.release();
  });
  expect(screen.getByLabelText("Close Example")).toBeEnabled();
  await act(async () => {
    await second.release();
  });
  expect(remote.targets).toStrictEqual([primary]);
  await expectStreamingAt(home);
  selected("Example");
});
test("Other finishes closing while Example is rechecked after the blank opens", async () => {
  const errors = context.mocks.sentry();
  const remote = await localPair();
  initSentry();
  const { proof, second } = await closeOtherBeforeExampleIsVerified(remote);
  const blank = created(remote);
  const renewed = remote.holdNextMembership("main");
  await proof.release();
  await renewed.received;
  await act(async () => {
    await second.release();
    await renewed.release();
  });
  expect(remote.targets).toStrictEqual([blank]);
  await expectStreamingAt("");
  selected("New tab");
  expect(errors.reports).toStrictEqual([]);
});
async function holdOtherCloseCheck() {
  const errors = context.mocks.sentry();
  const remote = await localPair();
  initSentry();
  const proof = remote.holdNextMembership("notes");
  click(screen.getByLabelText("Close Other"));
  await proof.received;
  return { errors, remote, proof };
}
test.each([
  ["success", "before"],
  ["success", "after"],
  ["failure", "before"],
  ["failure", "after"],
] as const)(
  "Closing Other ignores a late lookup %s %s its native removal arrives",
  async (result, order) => {
    const { errors, remote, proof } = await holdOtherCloseCheck();
    remote.event("Target.targetDestroyed", { targetId: "notes" });
    await waitFor(() => {
      expect(screen.queryByLabelText("Close Other")).toBeNull();
    });
    const removed = () => {
      remote.nativeEvent("tab-removed", { ...sibling, windowId: 0 });
    };
    if (order === "after") {
      await act(removed);
    }
    await act(async () => {
      if (result === "failure") {
        await proof.releaseFailure("No target with given id found");
      } else {
        await proof.release();
      }
    });
    if (order === "before") {
      await act(removed);
    }
    await expectStreamingAt(home);
    expect(remote.targets).toStrictEqual([primary]);
    expect(errors.reports).toStrictEqual([]);
  },
);
test("A fresh close can start on resume before the obsolete window check replies", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const { errors, remote, proof } = await holdOtherCloseCheck();
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  visibility.changeTo("visible");
  await expectStreamingAt(home);
  await pickPage("Other", other);
  await sendTo(remote, "notes", "before obsolete check returns");
  await pickPage("Example", home);
  expect(screen.getByLabelText("Close Other")).toBeEnabled();
  const retry = remote.holdClose("notes");
  click(screen.getByLabelText("Close Other"));
  await retry.received;
  await act(async () => {
    await proof.releaseFailure("Window lookup failed");
  });
  expect(screen.getByLabelText("Close Other")).toBeDisabled();
  expect(tab("Other")).toHaveAttribute("aria-disabled", "true");
  expect(remote.targets).toStrictEqual([primary, { ...sibling, windowId: 0 }]);
  expect(
    screen.queryByText(/The browser action could not be completed/),
  ).toBeNull();
  expect(errors.reports).toStrictEqual([]);
  await retry.release();
  await waitFor(() => {
    expect(remote.targets).toStrictEqual([primary]);
  });
});
test("A detached page accepts input again while its close check is pending", async () => {
  const remote = await localPair();
  const sessionId = remote.pageSession("main");
  const proof = remote.holdNextMembership("main");
  click(screen.getByLabelText("Close Example"));
  await proof.received;
  await act(() => {
    remote.event("Target.detachedFromTarget", { sessionId });
  });
  await expectStreamingAt(home);
  await sendTo(remote, "main", "during check");
  await proof.release();
  await expectStreamingAt(other);
  expect(remote.targets).toStrictEqual([{ ...sibling, windowId: 0 }]);
  await sendTo(remote, "notes", "after close");
});
test("A detached page accepts input again after Chrome refuses its close", async () => {
  const remote = await localPair();
  const sessionId = remote.pageSession("main");
  remote.failNext("Target.closeTarget", "Close refused");
  const close = remote.holdNext("Target.closeTarget", "main");
  click(screen.getByLabelText("Close Example"));
  await close.received;
  await act(() => {
    remote.event("Target.detachedFromTarget", { sessionId });
  });
  expect(input()).toBeDisabled();
  await close.release();
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(home);
  await sendTo(remote, "main", "after refusal");
});
test("A failed window recheck after another tab opens leaves Other open and reports the error", async () => {
  const { errors, remote, proof } = await holdOtherCloseCheck();
  await act(() => {
    remote.duplicate("main");
  });
  const renewed = remote.holdNextMembership("notes");
  await proof.release();
  await renewed.received;
  await renewed.releaseFailure("Window lookup failed");
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(home);
  expect(remote.targets).toContainEqual({ ...sibling, windowId: 0 });
  expect(errors.reports).toMatchObject([{ type: "exception" }]);
});
test("A late title update cannot make a closed tab keep the window open", async () => {
  const remote = await localPair();
  const notes = { ...sibling, windowId: 0 };
  remote.acknowledgeNextCloseBeforeDestruction();
  click(screen.getByLabelText("Close Other"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
  await act(() => {
    remote.event("Target.targetInfoChanged", {
      targetInfo: { ...notes, type: "page", title: "Closing" },
    });
  });
  click(screen.getByLabelText("Close Example"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Example")).toBeNull();
  });
  await act(() => {
    remote.event("Target.targetDestroyed", { targetId: notes.targetId });
    remote.nativeEvent("tab-removed", notes);
  });
  expect(remote.targets).toStrictEqual([
    expect.objectContaining({ windowId: 0, url: "about:blank" }),
  ]);
  await expectStreamingAt("");
  await sendTo(remote, created(remote).targetId, "survivor");
});
test.each(["before", "after"])(
  "Closing a new tab with destruction %s its native receipt leaves Example usable",
  async (order) => {
    const errors = context.mocks.sentry();
    const remote = await localPair();
    initSentry();
    const creation = await startCreation(remote);
    const blank = created(remote);
    if (order === "after") {
      remote.acknowledgeNextCloseBeforeDestruction();
    }
    click(await screen.findByLabelText("Close New tab"));
    await waitFor(() => {
      expect(screen.queryByLabelText("Close New tab")).toBeNull();
    });
    await expectStreamingAt(home);
    await sendTo(remote, "main", "before receipt");
    await act(async () => {
      await creation.release();
    });
    selected("Example");
    expect(screen.queryByLabelText("Close New tab")).toBeNull();
    // Acknowledgement alone must not trigger a second close during cleanup.
    expect(remote.targets.includes(blank)).toBe(order === "after");
    if (order === "after") {
      await act(() => {
        remote.event("Target.targetDestroyed", { targetId: blank.targetId });
        remote.nativeEvent("tab-removed", blank);
      });
    }
    await expectStreamingAt(home);
    await sendTo(remote, "main", "after close");
    expect(screen.queryByRole("alert")).toBeNull();
    expect(errors.reports).toStrictEqual([]);
  },
);
test("A missing create receipt still reconnects after closing the new tab", async () => {
  const advance = browserRecoveryClock(context.signal);
  const remote = await localPair();
  await startCreation(remote);
  click(await screen.findByLabelText("Close New tab"));
  await expectStreamingAt(home);
  advance(30_001);
  await screen.findByText("Reconnecting…");
  advance(1001);
  await expectStreamingAt(home);
  await sendTo(remote, "main", "after reconnect");
  expect(remote.connections()).toBe(2);
  expect(remote.targets).toStrictEqual([primary, { ...sibling, windowId: 0 }]);
});
test("A second New tab can take input before the closed tab's receipt arrives", async () => {
  const remote = await localPair();
  const receipt = await startCreation(remote);
  expect(newTabButton()).toBeDisabled();
  click(await screen.findByLabelText("Close New tab"));
  await expectStreamingAt(home);
  expect(newTabButton()).toBeEnabled();
  await userEvent.click(newTabButton());
  await expectStreamingAt("");
  const next = created(remote);
  await sendTo(remote, next.targetId, "before receipt");
  await act(async () => {
    await receipt.release();
  });
  selected("New tab");
  await sendTo(remote, next.targetId, "after receipt");
});
test("Closing a tab discovered by lookup during preparation leaves Example usable", async () => {
  const errors = context.mocks.sentry();
  const { cdp, openPage } = arrangeNativePage(
    context,
    { targets: [primary, sibling], announceNewTargets: false },
    0,
  );
  await openPage();
  await expectStreamingAt(home);
  initSentry();
  const navigation = cdp.holdNext("Page.navigate");
  click(newTabButton());
  await navigation.received;
  click(await screen.findByLabelText("Close New tab"));
  await waitFor(() => {
    expect(cdp.targets).toStrictEqual([primary, sibling]);
  });
  await expectStreamingAt(home);
  await sendTo(cdp, "main", "before navigation reply");
  await act(async () => {
    await navigation.release();
  });
  await expectStreamingAt(home);
  await sendTo(cdp, "main", "after close");
  expect(screen.queryByRole("alert")).toBeNull();
  expect(errors.reports).toStrictEqual([]);
});
test("A late close rejection after target destruction leaves Example usable", async () => {
  const errors = context.mocks.sentry();
  const remote = await localPair();
  initSentry();
  remote.failNext("Target.closeTarget", "No target with given id found");
  const close = remote.holdNext("Target.closeTarget", "notes");
  click(screen.getByLabelText("Close Other"));
  await close.received;
  await act(() => {
    remote.event("Target.targetDestroyed", { targetId: "notes" });
    remote.nativeEvent("tab-removed", { ...sibling, windowId: 0 });
  });
  await act(async () => {
    await close.release();
  });
  await expectStreamingAt(home);
  expect(screen.queryByLabelText("Close Other")).toBeNull();
  await sendTo(remote, "main", "after removal");
  expect(errors.reports).toStrictEqual([]);
});
test("Delayed removals of two closed neighbors cannot interrupt closing Example", async () => {
  const { errors, remote, notes, third } = await openThreeTabs();
  for (const page of [third, notes]) {
    remote.acknowledgeNextCloseBeforeDestruction();
    const label = "Close " + page.title;
    click(screen.getByLabelText(label));
    await waitFor(() => {
      expect(screen.queryByLabelText(label)).toBeNull();
    });
    remote.event("Target.targetDestroyed", { targetId: page.targetId });
  }
  const proof = remote.holdNextMembership("main");
  click(screen.getByLabelText("Close Example"));
  await proof.received;
  await act(() => {
    remote.nativeEvent("tab-removed", third);
  });
  const renewed = remote.holdNextMembership("main");
  await proof.release();
  await renewed.received;
  await act(async () => {
    remote.nativeEvent("tab-removed", notes);
    await renewed.release();
  });
  expect(remote.targets).toStrictEqual([
    expect.objectContaining({ windowId: 0, url: "about:blank" }),
  ]);
  await expectStreamingAt("");
  selected("New tab");
  expect(errors.reports).toStrictEqual([]);
});
async function holdPreparedTabCheck(remote: Remote, trigger: HTMLElement) {
  const preparation = remote.holdNext("Page.navigate");
  await userEvent.click(trigger);
  await preparation.received;
  const proof = remote.holdNextMembership(created(remote).targetId);
  await preparation.release();
  return proof;
}
async function holdNewTabInfo() {
  const errors = context.mocks.sentry();
  const remote = await localPair();
  initSentry();
  const proof = await holdPreparedTabCheck(remote, newTabButton());
  await proof.received;
  const info = remote.holdNext(
    "Target.getTargetInfo",
    created(remote).targetId,
  );
  await proof.release();
  await info.received;
  return { remote, info, errors };
}
test("A late New tab reply cannot switch away from Example after resume", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const { remote, info, errors } = await holdNewTabInfo();
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  visibility.changeTo("visible");
  await expectStreamingAt(home);
  await act(async () => {
    await info.release();
  });
  selected("Example");
  await sendTo(remote, "main", "still here");
  expect(created(remote).url).toBe("about:blank");
  expect(errors.reports).toStrictEqual([]);
});
test("A late New tab failure leaves the user's choice of Other intact", async () => {
  const { remote, info, errors } = await holdNewTabInfo();
  await pickPage("Other", other);
  await act(async () => {
    await info.reject("Target lookup failed");
  });
  selected("Other");
  await sendTo(remote, "notes", "chosen");
  expect(
    screen.queryByText(/The browser action could not be completed/),
  ).toBeNull();
  expect(errors.reports).toStrictEqual([]);
});
test("Closing a new tab during its window check immediately restores input on Example", async () => {
  const remote = await localPair();
  const proof = await holdPreparedTabCheck(remote, newTabButton());
  await proof.received;
  click(await screen.findByLabelText("Close New tab"));
  await expectStreamingAt(home);
  await sendTo(remote, "main", "before window reply");
  await act(async () => {
    await proof.release();
  });
  selected("Example");
  expect(screen.queryByLabelText("Close New tab")).toBeNull();
});
test("Removing New tab elsewhere cancels its final lookup without reconnecting", async () => {
  const advance = browserRecoveryClock(context.signal);
  const { remote, info, errors } = await holdNewTabInfo();
  const blank = created(remote);
  await act(() => {
    remote.event("Target.targetDestroyed", { targetId: blank.targetId });
    remote.nativeEvent("tab-removed", blank);
  });
  await expectStreamingAt(home);
  advance(30_001);
  await sendTo(remote, "main", "after lookup deadline");
  expect(remote.connections()).toBe(1);
  await act(async () => {
    await info.release();
  });
  selected("Example");
  expect(errors.reports).toStrictEqual([]);
});
test("Closing Other keeps the switch to New tab active", async () => {
  const { remote, info } = await holdNewTabInfo();
  click(screen.getByLabelText("Close Other"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
  await info.release();
  await expectStreamingAt("");
  selected("New tab");
  await sendTo(remote, created(remote).targetId, "new page");
});
test("Closing a new tab before its final target lookup fails keeps Example usable", async () => {
  const { remote, info, errors } = await holdNewTabInfo();
  click(screen.getByLabelText("Close New tab"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close New tab")).toBeNull();
  });
  await expectStreamingAt(home);
  await sendTo(remote, "main", "before lookup failure");
  await act(async () => {
    await info.reject("No target with given id found");
  });
  await expectStreamingAt(home);
  await sendTo(remote, "main", "after close");
  expect(screen.queryByRole("alert")).toBeNull();
  expect(errors.reports).toStrictEqual([]);
});
test.each(["before", "during"])(
  "Closing New tab %s the final refresh keeps input on Example",
  async (timing) => {
    const { remote, info, errors } = await holdNewTabInfo();
    const close = remote.holdClose(created(remote).targetId);
    const refresh =
      timing === "during" ? remote.holdNextNative("getWindow") : null;
    if (refresh) {
      await info.release();
      await refresh.received;
    }
    click(screen.getByLabelText("Close New tab"));
    if (refresh) {
      await refresh.release();
    }
    await close.received;
    if (!refresh) {
      await act(async () => {
        await info.release();
      });
    }
    await expectStreamingAt(home);
    selected("Example");
    await sendTo(remote, "main", "before close");
    await act(async () => {
      await close.release();
    });
    await expectStreamingAt(home);
    selected("Example");
    await sendTo(remote, "main", "after close");
    expect(remote.targets).toStrictEqual([
      primary,
      { ...sibling, windowId: 0 },
    ]);
    expect(errors.reports).toStrictEqual([]);
  },
);
async function refuseNewTabClose(remote: Remote) {
  remote.failNext("Target.closeTarget", "Close refused");
  click(await screen.findByLabelText("Close New tab"));
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(home);
}
test("A refused close leaves the original page usable before the new tab receipt", async () => {
  const remote = await localPair();
  const receipt = await startCreation(remote);
  const blank = created(remote);
  await refuseNewTabClose(remote);
  await sendTo(remote, "main", "before receipt");
  click(newTabButton());
  await expectStreamingAt("");
  await act(async () => {
    await receipt.release();
  });
  expect(remote.targets).toContain(blank);
  expect(blank.url).toBe("about:blank");
  expect(remote.targets).toHaveLength(4);
  await sendTo(remote, remote.targets[3]!.targetId, "second blank");
});
test("A refused close during preparation cancels the switch to New tab", async () => {
  const remote = await localPair();
  const proof = await holdPreparedTabCheck(remote, newTabButton());
  await proof.received;
  await refuseNewTabClose(remote);
  await sendTo(remote, "main", "before window reply");
  await act(async () => {
    await proof.release();
  });
  await expectStreamingAt(home);
  selected("Example");
  await sendTo(remote, "main", "after refusal");
  expect(created(remote).url).toBe("about:blank");
});
test("A refused close cancels the final lookup without reconnecting", async () => {
  const advance = browserRecoveryClock(context.signal);
  const { remote, info, errors } = await holdNewTabInfo();
  await refuseNewTabClose(remote);
  advance(30_001);
  await sendTo(remote, "main", "after lookup deadline");
  await act(async () => {
    await info.release();
  });
  selected("Example");
  expect(remote.connections()).toBe(1);
  expect(created(remote).url).toBe("about:blank");
  expect(errors.reports).toMatchObject([{ type: "exception" }]);
});
test("A current New tab failure reports the error and keeps the prepared blank", async () => {
  const { remote, info, errors } = await holdNewTabInfo();
  await info.reject("Target lookup failed");
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(home);
  expect(created(remote).url).toBe("about:blank");
  expect(errors.reports).toMatchObject([{ type: "exception" }]);
});
test("Example takes input again after its session detaches and New tab fails", async () => {
  const { remote, info, errors } = await holdNewTabInfo();
  const sessionId = remote.pageSession("main");
  await act(() => {
    remote.event("Target.detachedFromTarget", { sessionId });
  });
  await info.reject("Target lookup failed");
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(home);
  await sendTo(remote, "main", "after failure");
  expect(errors.reports).toMatchObject([{ type: "exception" }]);
});
test("Closing New tab after Other moves restores input on Example", async () => {
  const { remote, info, errors } = await holdNewTabInfo();
  remote.move("notes", 1);
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
  click(screen.getByLabelText("Close New tab"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close New tab")).toBeNull();
  });
  await act(async () => {
    await info.release();
  });
  await expectStreamingAt(home);
  await sendTo(remote, "main", "after close");
  expect(remote.targets).toStrictEqual([primary, sibling]);
  expect(errors.reports).toStrictEqual([]);
});
test.each(["New tab", "Close Example"])(
  "Pausing %s before its final window check fails keeps Example usable",
  async (action) => {
    const errors = context.mocks.sentry();
    const visibility = context.mocks.browser.visibilityState("visible");
    const remote = await openWindow();
    initSentry();
    const proof = await holdPreparedTabCheck(
      remote,
      action === "New tab" ? newTabButton() : screen.getByLabelText(action),
    );
    await proof.received;
    visibility.changeTo("hidden");
    await screen.findByText("Viewing paused");
    await act(async () => {
      await proof.releaseFailure("Window lookup failed");
    });
    visibility.changeTo("visible");
    await expectStreamingAt(home);
    selected("Example");
    expect(remote.targets).toStrictEqual([
      primary,
      sibling,
      expect.objectContaining({ url: "about:blank", windowId: 0 }),
    ]);
    expect(errors.reports).toStrictEqual([]);
    expect(
      screen.queryByText(/The browser action could not be completed/),
    ).toBeNull();
  },
);
async function holdCloseVerification(
  remote: Remote,
  page: "Other" | "New tab",
) {
  const close = screen.getByLabelText("Close Other");
  if (page === "New tab") {
    return holdPreparedTabCheck(remote, close);
  }
  const proof = remote.holdNextMembership("notes");
  await userEvent.click(close);
  return proof;
}
test.each(["Other", "New tab"] as const)(
  "Closing Example while %s is being verified leaves one usable blank",
  async (page) => {
    const errors = context.mocks.sentry();
    const remote = await openWindow(0, [primary, { ...sibling, windowId: 0 }]);
    initSentry();
    const first = remote.holdClose("main");
    await userEvent.click(screen.getByLabelText("Close Example"));
    await first.received;
    const proof = await holdCloseVerification(remote, page);
    await proof.received;
    await first.release();
    await waitFor(() => {
      expect(screen.queryByLabelText("Close Example")).toBeNull();
    });
    await act(async () => {
      await proof.release();
    });
    expect(remote.targets).toStrictEqual([
      expect.objectContaining({ windowId: 0, url: "about:blank" }),
    ]);
    await expectStreamingAt("");
    selected("New tab");
    expect(errors.reports).toStrictEqual([]);
  },
);
test.each(["Example", "Other"])(
  "Moving Other while verifying Close %s keeps both pages in their own windows",
  async (label) => {
    const remote = await openWindow(0, [primary, { ...sibling, windowId: 0 }]);
    const proof = remote.holdNextMembership(
      label === "Example" ? "main" : "notes",
    );
    await userEvent.click(screen.getByLabelText("Close " + label));
    await proof.received;
    const refresh = remote.holdNextNative("getWindow");
    remote.move("notes", 1);
    await refresh.received;
    await act(async () => {
      await proof.release();
    });
    await refresh.release();
    await waitFor(() => {
      expect(screen.getByLabelText("Close Example")).toBeEnabled();
      expect(screen.queryByLabelText("Close Other")).toBeNull();
    });
    await expectStreamingAt(home);
    selected("Example");
    expect(remote.targets).toStrictEqual([primary, sibling]);
  },
);
test("browser-viewer-interaction-042 A late Other attachment cannot enable the disconnected viewer", async () => {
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
  await reopened.promise;
  await attachment.release();
  await userEvent.type(input(), "x");
  expect(input()).toBeDisabled();
  expect(remote.inputForTarget("notes")).toStrictEqual([]);
});
test("browser-viewer-interaction-048 The moved target survives a rejected create receipt", async () => {
  const remote = await openWindow();
  const receipt = await startCreation(remote);
  const target = created(remote);
  await failMovedCreation(remote, receipt);
  expect(remote.targets).toContainEqual(
    expect.objectContaining({ targetId: target.targetId, windowId: 42 }),
  );
  await expectStreamingAt(home);
  selected("Example");
});
test("browser-viewer-interaction-030 Recovery retries the first image on the original blank target", async () => {
  const remote = await openWindow();
  const creation = await startCreation(remote);
  const blank = created(remote);
  const first = remote.holdTargetFrames(blank.targetId);
  await creation.release();
  await first.received;
  expect(input()).toBeDisabled();
  first.release("!bad");
  const retry = remote.holdTargetFrames(blank.targetId);
  await screen.findByText("Reconnecting…");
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

function localPair() {
  return openWindow(0, [primary, { ...sibling, windowId: 0 }]);
}

test.each([
  ["049", "create receipt"],
  ["052", "membership"],
])(
  "browser-viewer-interaction-%s Another caller's destination survives the delayed %s",
  async (id) => {
    const remote = await openWindow();
    const creation = await startCreation(remote);
    const target = created(remote);
    const marker = target.url;
    expect(marker).toMatch(/^about:blank#.+/);
    if (id === "052") {
      const membership = remote.holdNextMembership(target.targetId);
      await creation.release();
      await membership.received;
      remote.beginNavigation(
        target.targetId,
        "https://user-navigation.example.com",
      );
      await membership.release();
    } else {
      remote.beginNavigation(
        target.targetId,
        "https://user-navigation.example.com",
      );
      await creation.release();
    }
    await screen.findByText(
      "The browser action could not be completed. Check the browser before trying again.",
    );
    await expectStreamingAt(home);
    selected("Example");
    expect(created(remote)).toMatchObject({
      targetId: target.targetId,
      url: marker,
      pendingUrl: "https://user-navigation.example.com",
    });
  },
);

test("browser-viewer-interaction-050 Native updates before the admission read still admit the local blank", async () => {
  const remote = await openWindow();
  const updatedTarget = remote.updateBeforeNextTabRead();
  await userEvent.click(newTabButton());
  await waitFor(() => {
    return selected("New tab");
  });
  await expectStreamingAt("");
  expect(created(remote)).toMatchObject({
    targetId: await updatedTarget,
    windowId: 0,
    url: "about:blank",
  });
});
test("browser-viewer-interaction-058 Mailto reaches the selected remote document intact", async () => {
  const uri = "mailto:user@example.com";
  const remote = await editingRemote(uri);
  await userEvent.keyboard("{Enter}");
  await waitFor(() => {
    return expect(remote.targets[0]?.url).toBe(uri);
  });
  await expectStreamingAt(uri);
});
test("browser-viewer-interaction-076 Draft focus survives closing Other", async () => {
  const remote = await localPair();
  await userEvent.click(tab("Other"));
  await expectStreamingAt(other);
  const close = remote.holdClose("notes");
  await userEvent.click(screen.getByLabelText("Close Other"));
  await close.received;
  await replaceDraft("draft.example");
  await close.release();
  await waitFor(() => {
    return selected("Example");
  });
  expect(remote.targets).toStrictEqual([primary]);
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("draft.example");
});
test("browser-viewer-interaction-079 A removed keyboard target returns focus once", async () => {
  const remote = await localPair();
  await userEvent.click(tab("Example"));
  await userEvent.keyboard("{ArrowRight}");
  expect(tab("Other")).toHaveFocus();
  remote.event("Target.targetDestroyed", { targetId: "notes" });
  await waitFor(() => {
    return expect(tab("Example")).toHaveFocus();
  });
  await replaceDraft("keep-focus.example");
  const target = remote.targets[0]!;
  target.title = "Updated report";
  remote.event("Target.targetInfoChanged", {
    targetInfo: { ...target, type: "page" },
  });
  await waitFor(() => {
    return selected("Updated report");
  });
  expect(field()).toHaveValue("keep-focus.example");
  expect(field()).toHaveFocus();
});
test("browser-viewer-interaction-080 Other receives tab focus before its first image", async () => {
  const remote = await localPair();
  const image = remote.holdTargetFrames("notes");
  await userEvent.click(screen.getByLabelText("Close Example"));
  await image.received;
  await waitFor(() => {
    return expect(tab("Other")).toHaveFocus();
  });
  selected("Other");
  expect(input()).toBeDisabled();
  image.release();
  await expectStreamingAt(other);
});

function presentPreview() {
  expect(screen.getByRole("img", { name: "Live browser view" })).toBeVisible();
  expect(screen.queryByText("Connecting to browser…")).toBeNull();
}
test("browser-viewer-interaction-082 Other retains its image while its visible page refreshes", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await localPair();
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
  const remote = await openWindow();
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
  const remote = await openWindow();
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
  const remote = await localPair();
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
  const remote = await localPair();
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
function insertText(text: string) {
  fireEvent.input(input(), {
    target: { value: text },
    inputType: "insertText",
    data: text,
  });
}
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
function inserted(remote: Remote, target: string) {
  return remote
    .inputForTarget(target)
    .filter((e) => {
      return e.method === "Input.insertText";
    })
    .map((e) => {
      return e.params?.text;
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
test("A keydown without a key preserves native deletion and the next key pair", async () => {
  const remote = await openWindow();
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
  const remote = await localPair();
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
  const remote = await openWindow();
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
  const remote = await openWindow();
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
  const remote = await openWindow();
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
test("browser-viewer-interaction-059 Remote keyboard hints track the current field outside composition", async () => {
  const remote = await openWindow();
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
  const remote = await openWindow();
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
  const remote = await openWindow();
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
test("browser-viewer-interaction-078 A late failure restores Example without displacing a chosen draft", async () => {
  const remote = await localPair();
  remote.failNext("Target.closeTarget", "Close refused");
  const denied = remote.holdNext("Target.closeTarget", "main");
  await userEvent.click(screen.getByLabelText("Close Example"));
  await denied.received;
  await userEvent.click(screen.getByLabelText("Close Other"));
  await waitFor(() => {
    selected("Example");
    expect(tab("Example")).toHaveAttribute("aria-disabled", "true");
    expect(
      remote.targets.some((page) => {
        return page.targetId === "notes";
      }),
    ).toBeFalsy();
  });
  await replaceDraft("chosen.example/draft");
  await denied.release();
  await screen.findByRole("alert");
  expect(tab("Example")).not.toHaveAttribute("aria-disabled", "true");
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("chosen.example/draft");
  await sendTo(remote, "main", "after refusal");
});
test("browser-viewer-interaction-084 Resuming after a rejected stop requires a fresh picture", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow();
  remote.failNext("Page.stopScreencast", "Stop failed");
  const stop = remote.holdNext("Page.stopScreencast");
  visibility.changeTo("hidden");
  await stop.received;
  const image = remote.holdTargetFrames("main");
  visibility.changeTo("visible");
  await stop.release();
  await screen.findByText("Reconnecting…");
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
  const remote = await openWindow();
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
  const remote = await openWindow();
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
  await next.received;
  expect(input()).toBeDisabled();
  next.release();
  await expectStreamingAt(home);
});
async function choosePng() {
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.click(await screen.findByText("Image format"));
  await userEvent.click(await screen.findByText("PNG"));
}
test("browser-viewer-interaction-087 Navigation completion permits PNG after its first capture was rejected", async () => {
  const remote = await openWindow();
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
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow();
  const prep = remote.holdNextMembership("main");
  remote.frame("!broken", remote.pageSession("main"));
  await screen.findByText("Reconnecting…");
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
test("browser-viewer-interaction-105 Resumed input commits only the new text", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow();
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
test("browser-viewer-interaction-123 An ordinary Page enable failure disables the viewer", async () => {
  const session = arrangeNativePage(context);
  session.cdp.failNext("Page.enable", "Page not available");
  await session.openPage();
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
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
test("browser-viewer-interaction-110 The original text error belongs to Example and omits the input", async () => {
  const reports = context.mocks.sentry();
  const remote = await localPair();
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
  const remote = await localPair();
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
  const remote = await localPair();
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
  const remote = await localPair();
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
async function returnAfterShiftCleanup(rejectRelease: boolean) {
  const remote = await localPair();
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
  const remote = await localPair();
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
  const remote = await localPair();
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

async function separateImages(remote: Remote) {
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.hover(await screen.findByText("Connection mode"));
  await userEvent.click(await screen.findByText("Separate image connection"));
  await expectStreamingAt(home);
  expect(remote.activeConnections()).toBe(2);
}
test("browser-viewer-interaction-125 The recovered frames connection keeps Other's input on its new session", async () => {
  const remote = await localPair();
  await separateImages(remote);
  const obsolete = remote.holdNextMembership("notes");
  await userEvent.click(tab("Other"));
  await obsolete.received;
  const next = remote.holdTargetFrames("notes");
  remote.disconnect({ code: 1006 }, 1);
  await screen.findByText("Reconnecting…");
  expect(input()).toBeDisabled();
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
function tabStripResizer() {
  const budget = screen
    .getByLabelText("Close Example")
    .closest("[data-browser-tab-budget]");
  if (!budget) {
    throw new Error("Missing browser tab budget");
  }
  const size = vi.spyOn(budget, "getBoundingClientRect");
  return (width: number) => {
    size.mockReturnValue(new DOMRect(0, 0, width, 44));
    window.dispatchEvent(new Event("resize"));
  };
}
test("A tab awaiting a close reply cannot be selected from All tabs or by Chrome", async () => {
  const remote = await localPair();
  const close = remote.holdClose("notes");
  click(screen.getByLabelText("Close Other"));
  await close.received;
  const resize = tabStripResizer();
  resize(90);
  await userEvent.click(await screen.findByLabelText("All tabs"));
  const otherTab = await screen.findByText("Other", {
    selector: '[role="menuitemradio"] span',
  });
  expect(otherTab.closest('[role="menuitemradio"]')).toHaveAttribute(
    "aria-disabled",
    "true",
  );
  await userEvent.keyboard("{Escape}");
  remote.event("BrowserUse.activeTargetChanged", { targetId: "notes" });
  await sendTo(remote, "main", "still on Example");
  resize(480);
  await expect(screen.findByLabelText("Close Other")).resolves.toBeDisabled();
  expect(tab("Other")).toHaveAttribute("aria-disabled", "true");
  await close.release();
  await expectStreamingAt(home);
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
});
async function hideOtherDuringRefusedClose() {
  const remote = await localPair();
  remote.failNext("Target.closeTarget", "Close refused");
  const close = remote.holdNext("Target.closeTarget", "notes");
  click(screen.getByLabelText("Close Other"));
  await close.received;
  const proof = remote.holdNextMembership("notes");
  remote.duplicate("main");
  await proof.received;
  await proof.releaseFailure("Window lookup failed");
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
  return { remote, close };
}
test("A tab awaiting a close reply stays reserved across a failed window lookup", async () => {
  const { remote, close } = await hideOtherDuringRefusedClose();
  remote.duplicate("main");
  await expect(screen.findByLabelText("Close Other")).resolves.toBeDisabled();
  expect(tab("Other")).toHaveAttribute("aria-disabled", "true");
  await close.release();
  await screen.findByText(/The browser action could not be completed/);
  expect(screen.getByLabelText("Close Other")).toBeEnabled();
  await pickPage("Other", other);
  await sendTo(remote, "notes", "after revalidation");
});
test("A refused close is reported before the next successful window lookup", async () => {
  const { remote, close } = await hideOtherDuringRefusedClose();
  await close.release();
  await screen.findByText(/The browser action could not be completed/);
  expect(screen.queryByLabelText("Close Other")).toBeNull();
  await sendTo(remote, "main", "while unverified");
  remote.duplicate("main");
  await expect(screen.findByLabelText("Close Other")).resolves.toBeEnabled();
  await pickPage("Other", other);
  await sendTo(remote, "notes", "after refusal");
});
test("A refused close remains visible while Other is in the tab menu", async () => {
  const remote = await localPair();
  remote.failNext("Target.closeTarget", "Close refused");
  const denial = remote.holdNext("Target.closeTarget", "notes");
  click(screen.getByLabelText("Close Other"));
  await denial.received;
  const resize = tabStripResizer();
  resize(90);
  await screen.findByLabelText("All tabs");
  expect(screen.queryByLabelText("Close Other")).toBeNull();
  await denial.release();
  await screen.findByText(/The browser action could not be completed/);
  resize(480);
  await expect(screen.findByLabelText("Close Other")).resolves.toBeEnabled();
  await pickPage("Other", other);
  await sendTo(remote, "notes", "after refusal");
});
test("browser-viewer-interaction-164 Widening removes the focused picker without stealing a later draft", async () => {
  await localPair();
  const resize = tabStripResizer();
  resize(90);
  const picker = await screen.findByLabelText("All tabs");
  picker.focus();
  expect(picker).toHaveFocus();
  resize(480);
  await waitFor(() => {
    return expect(tab("Example")).toHaveFocus();
  });
  expect(screen.queryByLabelText("All tabs")).toBeNull();
  resize(90);
  await screen.findByLabelText("All tabs");
  await replaceDraft("chosen.example/draft");
  resize(480);
  await waitFor(() => {
    return expect(screen.queryByLabelText("All tabs")).toBeNull();
  });
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("chosen.example/draft");
});

test.each([
  ["browser-viewer-interaction-064", "address"],
  ["Control: current read", "remote"],
] as const)(
  "%s A password-context reply reaches the browser while %s has focus",
  async (_case, destination) => {
    const remote = await openWindow();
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

test("An address first typed after creation fails can navigate the existing Example tab", async () => {
  const remote = await openWindow();
  const creating = await startCreation(remote);
  await failMovedCreation(remote, creating);
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue(home);
  await navigateFromEditor(remote, "main", "retained.example/path");
  await userEvent.click(input());
  await navigateFromEditor(remote, "main", "after-failure.example/path");
});

test.each(["blur", "viewer"] as const)(
  "Leaving the failed creation draft via %s keeps its destination fenced",
  async (exit) => {
    const remote = await openWindow();
    const creating = await startCreation(remote);
    await userEvent.click(field());
    await failMovedCreation(remote, creating);
    await replaceDraft("retained.example/path");
    await userEvent.keyboard("{Enter}");
    expect(field()).toHaveValue("retained.example/path");
    expect(field()).toHaveFocus();
    selected("Example");
    if (exit === "blur") {
      field().blur();
    } else {
      await userEvent.click(input());
    }
    expect(field()).not.toHaveFocus();
    await replaceDraft("after-failure.example/path");
    await userEvent.keyboard("{Enter}");
    expect(field()).toHaveValue("after-failure.example/path");
    selected("Example");
    expect(
      remote.targets.find((target) => {
        return target.targetId === "main";
      })?.url,
    ).toBe(home);
    await userEvent.keyboard("{Escape}");
    await navigateFromEditor(remote, "main", "after-failure.example/path");
    expect(
      remote.targets.find((target) => {
        return target.targetId === "main";
      })?.url,
    ).toBe("http://after-failure.example/path");
  },
);

test("A stale capture reply after returning to a navigating page cannot authorize typing", async () => {
  const documentState = context.mocks.browser.visibilityState("visible");
  const remote = await openWindow();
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
  const browser = await editingRemote("///invalid");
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

test("browser-viewer-interaction-045 the original tab receives its key release before detachment during bridge recovery", async () => {
  const advance = browserRecoveryClock(context.signal);
  const remote = await openWindow();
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

test("browser-viewer-interaction-006 A rejected address survives native detach and attach in the selected window", async () => {
  const remote = await editingRemote("///invalid");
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

test("browser-viewer-interaction-133 Closing a pending selection preserves the explicitly chosen final page through a late native read", async () => {
  const finalPage = {
    targetId: "final",
    title: "Last",
    url: "https://last.example/",
    windowId: 0,
  };
  const remote = await openWindow(0, [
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

function removeScopedPage(remote: Remote, id: string) {
  const index = remote.targets.findIndex((t) => {
    return t.targetId === id;
  });
  expect(index).toBeGreaterThanOrEqual(0);
  const [target] = remote.targets.splice(index, 1);
  remote.event("Target.targetDestroyed", { targetId: id });
  remote.nativeEvent("tab-removed", target);
}
test("browser-viewer-interaction-148 Destruction during membership admits only the surviving scoped tab", async () => {
  const survivor = { ...sibling, windowId: 0 };
  const foreign = {
    targetId: "foreign",
    title: "Foreign",
    url: "https://foreign.example/",
    windowId: 29,
  };
  const peer = await openWindow(0, [primary, survivor, foreign]);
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
    const peer = await localPair();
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
  const remote = await editingRemote("https://draft.example/");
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
