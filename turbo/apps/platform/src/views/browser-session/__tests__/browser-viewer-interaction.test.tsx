import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect, vi } from "vitest";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  arrangeNativePage,
  expectStreamingAt,
} from "./browser-native-page-fixture.ts";
import {
  created,
  documentArrives,
  field,
  home,
  input,
  localPair,
  navigateFromEditor,
  newTabButton,
  openWindow,
  other,
  primary,
  replaceDraft,
  selected,
  sibling,
  startCreation,
  tab,
  type Remote,
} from "./browser-viewer-interaction-test-helpers.ts";

const context = testContext();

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

test("browser-viewer-interaction-008 The focused empty editor survives a moved creation", async () => {
  const remote = await openWindow(context);
  const receipt = await startCreation(remote);
  await userEvent.click(field());
  await failMovedCreation(remote, receipt);
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("");
  await userEvent.click(input());
  await navigateFromEditor(remote, "main", "after-failure.example/path");
});

test("browser-viewer-interaction-011 Escape from a failed creation lets the user address Example again", async () => {
  const remote = await openWindow(context);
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
  const remote = await openWindow(context, 0, [sibling]);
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
    const remote = await openWindow(context, owner);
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
  const remote = await openWindow(context);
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
  const remote = await openWindow(context, 0, [
    primary,
    { ...sibling, windowId: 0 },
  ]);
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
  const remote = await openWindow(context);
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
    const remote = await openWindow(context);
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

test("browser-viewer-interaction-043 The first tab belongs to the empty assigned window", async () => {
  const remote = await openWindow(context, 0, [sibling]);
  await userEvent.click(newTabButton());
  await expectStreamingAt("");
  selected("New tab");
  expect(field()).toHaveFocus();
  expect(remote.targets).toStrictEqual([
    sibling,
    expect.objectContaining({ url: "about:blank", windowId: 0 }),
  ]);
});

test("browser-viewer-interaction-017 Closing two established tabs never adopts the abandoned creation", async () => {
  const remote = await openWindow(context);
  const outstanding = await startCreation(remote);
  const abandoned = created(remote).targetId;
  await userEvent.click(screen.getByLabelText("Close Example"));
  await expectStreamingAt("");
  selected("New tab");
  expect(
    remote.targets.some((t) => {
      return t.targetId === "main";
    }),
  ).toBeFalsy();
  const replacement = remote.targets.find((t) => {
    return t.targetId !== abandoned && t.windowId === 0;
  });
  if (!replacement || replacement.url !== "about:blank") {
    throw new Error("Missing prepared blank");
  }
  await userEvent.click(
    screen.getByLabelText("Close New tab", {
      selector: `[data-close-target="${replacement.targetId}"]`,
    }),
  );
  await waitFor(() => {
    expect(remote.targets).not.toContain(replacement);
    expect(input()).toBeEnabled();
    selected("New tab");
  });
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

test("browser-viewer-interaction-019 Concurrent closes leave one usable blank in the original window", async () => {
  const remote = await openWindow(context, 0, [
    primary,
    { ...sibling, windowId: 0 },
  ]);
  const first = remote.holdClose("main");
  await userEvent.click(screen.getByLabelText("Close Example"));
  await first.received;
  const second = remote.holdClose("notes");
  await userEvent.click(screen.getByLabelText("Close Other"));
  await second.received;
  expect(remote.targets).toStrictEqual(
    expect.arrayContaining([
      primary,
      { ...sibling, windowId: 0 },
      expect.objectContaining({ url: "about:blank", windowId: 0 }),
    ]),
  );
  await second.release();
  await first.release();
  await expectStreamingAt("");
  selected("New tab");
  expect(remote.targets).toStrictEqual([
    expect.objectContaining({ windowId: 0, url: "about:blank" }),
  ]);
});

test("browser-viewer-interaction-048 The moved target survives a rejected create receipt", async () => {
  const remote = await openWindow(context);
  const receipt = await startCreation(remote);
  const target = created(remote);
  await failMovedCreation(remote, receipt);
  expect(remote.targets).toContainEqual(
    expect.objectContaining({ targetId: target.targetId, windowId: 42 }),
  );
  await expectStreamingAt(home);
  selected("Example");
});

test.each([
  ["049", "create receipt"],
  ["052", "membership"],
])(
  "browser-viewer-interaction-%s Another caller's destination survives the delayed %s",
  async (id) => {
    const remote = await openWindow(context);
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
  const remote = await openWindow(context);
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

test("browser-viewer-interaction-076 Draft focus survives closing Other", async () => {
  const remote = await localPair(context);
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
  const remote = await localPair(context);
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
  const remote = await localPair(context);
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

test("browser-viewer-interaction-078 A late failure restores Example without displacing a chosen draft", async () => {
  const remote = await localPair(context);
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
});

test("browser-viewer-interaction-164 Widening removes the focused picker without stealing a later draft", async () => {
  await localPair(context);
  const budget = screen
    .getByLabelText("Close Example")
    .closest("[data-browser-tab-budget]");
  if (!budget) {
    throw new Error("Missing browser tab budget");
  }
  const size = vi.spyOn(budget, "getBoundingClientRect");
  function resize(width: number) {
    size.mockReturnValue(new DOMRect(0, 0, width, 44));
    window.dispatchEvent(new Event("resize"));
  }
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

test("An address first typed after creation fails can navigate the existing Example tab", async () => {
  const remote = await openWindow(context);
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
    const remote = await openWindow(context);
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
