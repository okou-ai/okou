import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect } from "vitest";

import { queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

type MockChatLifecycleOptions = NonNullable<
  Parameters<typeof mockChatLifecycle>[1]
>;

function normalizedText(element: Element): string {
  return element.textContent?.replace(/\s+/gu, " ").trim() ?? "";
}

export function findFastControl(
  role: "button" | "link" | "menuitem" | "radio" | "tab",
  name: string | RegExp,
  container: ParentNode = document.body,
): Promise<HTMLElement> {
  return waitFor(() => {
    const control = queryFastControl(role, name, container);
    if (!control) {
      throw new Error(`${role} ${String(name)} not found`);
    }
    return control;
  });
}

export async function expectNativeMetaClick(
  context: TestContext,
  link: HTMLElement,
) {
  // Inspect the bubbling click after the router, then suppress Happy DOM's
  // same-window navigation for a browser-owned new-tab gesture.
  const activation = context.mocks.deferred<{
    claimed: boolean;
    meta: boolean;
  }>();
  document.addEventListener(
    "click",
    (event) => {
      activation.resolve({
        claimed: event.defaultPrevented,
        meta: event.metaKey,
      });
      event.preventDefault();
    },
    { once: true, signal: context.signal },
  );
  const user = userEvent.setup();
  await user.keyboard("{Meta>}");
  await user.click(link);
  await user.keyboard("{/Meta}");
  await expect(activation.promise).resolves.toStrictEqual({
    claimed: false,
    meta: true,
  });
}

/** A radio is named by its wrapping label through aria-labelledby. */
function radioLabel(role: string, candidate: HTMLElement): string | null {
  const id =
    role === "radio" ? candidate.getAttribute("aria-labelledby") : null;
  const label = id ? document.getElementById(id) : null;
  return label ? normalizedText(label) : null;
}

export function queryFastControl(
  role: "button" | "link" | "menuitem" | "radio" | "tab",
  name: string | RegExp,
  container: ParentNode = document.body,
): HTMLElement | null {
  return (
    queryAllByRoleFast(role, container).find((candidate) => {
      const label =
        candidate.getAttribute("aria-label") ?? radioLabel(role, candidate);
      const text = normalizedText(candidate);
      return typeof name === "string"
        ? label === name || text === name
        : name.test(label ?? text);
    }) ?? null
  );
}

export async function findComposer(): Promise<HTMLElement> {
  return await waitFor(() => {
    const editor = document.querySelector<HTMLElement>(
      '[data-slot="chat-composer-card"] [contenteditable="true"]',
    );
    if (!editor) {
      throw new Error("Composer editor not found");
    }
    return editor;
  });
}

export function createMessageExperienceHelpers(context: TestContext) {
  function installMessageExperienceChat(
    options: MockChatLifecycleOptions = {},
  ): ReturnType<typeof mockChatLifecycle> {
    context.mocks.api(browserContract.get, ({ respond }) => {
      return respond(404, {
        error: {
          code: "BROWSER_NOT_FOUND",
          message: "Managed browser not found",
        },
      });
    });
    return mockChatLifecycle(context, options);
  }

  return { installMessageExperienceChat };
}
