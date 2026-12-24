import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect } from "vitest";
import { fill, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  arrangeNativePage,
  expectStreamingAt,
} from "./browser-native-page-fixture.ts";

export const home = "https://example.com";
export const other = "https://other.example.com";
export const primary = Object.freeze({
  targetId: "main",
  title: "Example",
  url: home,
  windowId: 0,
});
export const sibling = Object.freeze({
  targetId: "notes",
  title: "Other",
  url: other,
  windowId: 1,
});

export function field() {
  return screen.getByRole<HTMLInputElement>("textbox", { name: "Address" });
}

export function input() {
  return screen.getByLabelText("Remote browser input");
}

export function tab(label: string) {
  const result = queryAllByRoleFast("tab").find((el) => {
    return el.getAttribute("aria-label") === label;
  });
  if (!result) {
    throw new Error("Missing browser tab " + label);
  }
  return result;
}

export async function replaceDraft(value: string) {
  const editor = field();
  await fill(editor, value);
  expect(editor).toHaveValue(value);
}

export async function editingRemote(context: TestContext, draft: string) {
  const session = arrangeNativePage(context);
  await session.openPage();
  await expectStreamingAt(home);
  await replaceDraft(draft);
  return session.cdp;
}

export type Remote = Awaited<ReturnType<typeof editingRemote>>;

export async function openWindow(
  context: TestContext,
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

export function localPair(context: TestContext) {
  return openWindow(context, 0, [primary, { ...sibling, windowId: 0 }]);
}

export function newTabButton() {
  return screen.getByLabelText("New tab", {
    selector: "button[data-browser-new-tab]",
  });
}

export function selected(label: string) {
  expect(tab(label)).toHaveAttribute("aria-selected", "true");
}

export function created(remote: Remote) {
  const page = remote.targets.find((target) => {
    return target.targetId.startsWith("created-");
  });
  if (!page) {
    throw new Error("No created remote page");
  }
  return page;
}

export async function startCreation(remote: Remote) {
  const receipt = remote.holdNextNative("createTab");
  await userEvent.click(newTabButton());
  await receipt.received;
  expect(field()).toHaveFocus();
  expect(field()).toHaveValue("");
  return receipt;
}

export async function navigateFromEditor(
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

export async function documentArrives(
  remote: Remote,
  targetId: string,
  url: string,
) {
  remote.navigate(remote.pageSession(targetId), url);
  await waitFor(() => {
    return selected(new URL(url).hostname);
  });
}

export function presentPreview() {
  expect(screen.getByRole("img", { name: "Live browser view" })).toBeVisible();
  expect(screen.queryByText("Connecting to browser…")).toBeNull();
}

export function insertText(text: string) {
  fireEvent.input(input(), {
    target: { value: text },
    inputType: "insertText",
    data: text,
  });
}

export function inserted(remote: Remote, target: string) {
  return remote
    .inputForTarget(target)
    .filter((e) => {
      return e.method === "Input.insertText";
    })
    .map((e) => {
      return e.params?.text;
    });
}
