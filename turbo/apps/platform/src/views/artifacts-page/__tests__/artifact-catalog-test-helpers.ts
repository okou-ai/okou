import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { screen } from "@testing-library/react";
import { vi } from "vitest";

import {
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

/** happy-dom does not lay out the catalog scroll viewport. */
export function mockArtifactCatalogViewport(): void {
  const measure = HTMLElement.prototype.getBoundingClientRect;
  vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
    function (this: HTMLElement) {
      return this.dataset.slot === "scroll-area-viewport"
        ? new DOMRect(0, 0, 1280, 800)
        : measure.call(this);
    },
  );
}

export function artifact(
  overrides: Partial<ArtifactSummary> = {},
): ArtifactSummary {
  const result = {
    id: "a0000000-0000-4000-a000-000000000001",
    kind: "file" as const,
    title: "launch-plan.txt",
    thumbnail: null,
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
    ...overrides,
  };
  if (result.kind === "shared-thread") {
    if (!result.sharedThreadId) {
      throw new Error("Shared conversation fixtures require a destination");
    }
    return {
      ...result,
      kind: result.kind,
      sharedThreadId: result.sharedThreadId,
    };
  }
  return { ...result, kind: result.kind };
}

export function setupArtifactCatalogPage(
  context: TestContext,
  options: {
    readonly path?: string;
  } = {},
): Promise<void> {
  return setupPage({
    context,
    path: options.path ?? "/artifacts",
  });
}

export function queryButtonByName(
  name: string,
  container: ParentNode = document.body,
): HTMLElement | undefined {
  return queryAllByRoleFast("button", container).find((candidate) => {
    return (
      candidate.textContent?.trim() === name ||
      candidate.getAttribute("aria-label") === name
    );
  });
}

export function getButtonByName(
  name: string,
  container: ParentNode = document.body,
): HTMLElement {
  const button = queryButtonByName(name, container);
  if (!button) {
    throw new Error(`Expected button named "${name}"`);
  }
  return button;
}

/** A `SegmentControl` choice (Base UI radio), by its text or label. */
export function getRadioByName(
  name: string,
  container: ParentNode = document.body,
): HTMLElement {
  const radio = queryAllByRoleFast("radio", container).find((candidate) => {
    return (
      candidate.textContent?.trim() === name ||
      candidate.getAttribute("aria-label") === name
    );
  });
  if (!radio) {
    throw new Error(`Expected radio named "${name}"`);
  }
  return radio;
}

export async function findArtifactAction(title: string): Promise<HTMLElement> {
  const titleElement = await screen.findByText(title);
  const action = titleElement.closest<HTMLElement>(
    'a[href], button, [role="button"]',
  );
  if (!action) {
    throw new Error(`Expected an artifact action for "${title}"`);
  }
  return action;
}

/** The catalog's main region: its toolbar and the scroll region below it. */
export function getCatalogMain(): HTMLElement {
  const main = document.querySelector<HTMLElement>("main");
  if (!main) {
    throw new Error("Expected the artifact catalog main region");
  }
  return main;
}

/** The element that scrolls the catalog results under the toolbar. */
export function getCatalogViewport(): HTMLElement {
  // The toolbar's type tabs scroll sideways on their own; skip that scroller.
  const viewport = Array.from(
    getCatalogMain().querySelectorAll<HTMLElement>(
      '[data-slot="scroll-area-viewport"]',
    ),
  ).find((candidate) => {
    return !candidate.querySelector('[role="tablist"]');
  });
  if (!viewport) {
    throw new Error("Expected the artifact catalog scroll region");
  }
  return viewport;
}

/** Put the last item just past the 60-row local page boundary. */
export function acrossPages(
  first: ArtifactSummary,
  last: ArtifactSummary,
  count = 59,
) {
  return [
    { ...first, createdAt: "2026-03-01T00:00:00Z" },
    ...Array.from({ length: count }, (_, i) => {
      return artifact({
        id: crypto.randomUUID(),
        title: "Record " + i,
        kind: first.kind,
        category: first.category,
        createdAt: "2026-02-01T00:00:00Z",
      });
    }),
    { ...last, createdAt: "2026-01-01T00:00:00Z" },
  ];
}
