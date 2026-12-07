import { act, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ScrollArea, ScrollBar } from "../scroll-area";

const FOCUS_OUTLINE_CLASSES = [
  "focus-visible:outline-solid",
  "focus-visible:outline-2",
  "focus-visible:-outline-offset-2",
  "focus-visible:outline-ring",
];

afterEach(() => {
  vi.restoreAllMocks();
});

async function flushMicrotasks() {
  await act(async () => {
    await Promise.resolve();
  });
}

describe("ScrollArea.Viewport", () => {
  it("keeps outline-none without focus-visible outline classes when tabIndex is -1", async () => {
    render(
      <ScrollArea.Root>
        <ScrollArea.Viewport data-testid="viewport" tabIndex={-1}>
          <ScrollArea.Content>Transcript</ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>,
    );
    await flushMicrotasks();

    const viewport = screen.getByTestId("viewport");
    expect(viewport).toHaveAttribute("tabindex", "-1");
    expect(viewport).toHaveClass("outline-none");
    for (const className of FOCUS_OUTLINE_CLASSES) {
      expect(viewport).not.toHaveClass(className);
    }
  });

  it("applies the inset focus-visible outline when tabIndex is 0", async () => {
    render(
      <ScrollArea.Root>
        <ScrollArea.Viewport data-testid="viewport" tabIndex={0}>
          <ScrollArea.Content>Sidebar list</ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>,
    );
    await flushMicrotasks();

    const viewport = screen.getByTestId("viewport");
    expect(viewport).toHaveAttribute("tabindex", "0");
    expect(viewport).toHaveClass("outline-none", ...FOCUS_OUTLINE_CLASSES);
  });

  it("omits Base UI's tabIndex and the outline when the viewport is not focusable", async () => {
    render(
      <ScrollArea.Root>
        <ScrollArea.Viewport data-testid="viewport" focusable={false}>
          <ScrollArea.Content>
            <a href="#first">First row</a>
          </ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>,
    );
    await flushMicrotasks();

    const viewport = screen.getByTestId("viewport");
    Object.defineProperties(viewport, {
      clientHeight: { configurable: true, value: 100 },
      scrollHeight: { configurable: true, value: 300 },
      clientWidth: { configurable: true, value: 200 },
      scrollWidth: { configurable: true, value: 200 },
    });
    fireEvent.scroll(viewport);
    await flushMicrotasks();

    expect(viewport).not.toHaveAttribute("tabindex");
    expect(viewport).toHaveClass("outline-none");
    for (const className of FOCUS_OUTLINE_CLASSES) {
      expect(viewport).not.toHaveClass(className);
    }
  });

  it("matches Base UI overflow tabbability when tabIndex is omitted", async () => {
    render(
      <>
        <ScrollArea.Root>
          <ScrollArea.Viewport data-testid="fitting">
            <ScrollArea.Content>Fits</ScrollArea.Content>
          </ScrollArea.Viewport>
        </ScrollArea.Root>
        <ScrollArea.Root>
          <ScrollArea.Viewport data-testid="overflowing">
            <ScrollArea.Content>Overflows</ScrollArea.Content>
          </ScrollArea.Viewport>
        </ScrollArea.Root>
      </>,
    );
    await flushMicrotasks();

    const fitting = screen.getByTestId("fitting");
    const overflowing = screen.getByTestId("overflowing");

    Object.defineProperties(fitting, {
      clientHeight: { configurable: true, value: 100 },
      scrollHeight: { configurable: true, value: 100 },
      clientWidth: { configurable: true, value: 200 },
      scrollWidth: { configurable: true, value: 200 },
    });
    Object.defineProperties(overflowing, {
      clientHeight: { configurable: true, value: 100 },
      scrollHeight: { configurable: true, value: 300 },
      clientWidth: { configurable: true, value: 200 },
      scrollWidth: { configurable: true, value: 200 },
    });

    fireEvent.scroll(fitting);
    fireEvent.scroll(overflowing);
    await flushMicrotasks();

    expect(overflowing).toHaveAttribute("tabindex", "0");
    expect(overflowing).toHaveClass("outline-none", ...FOCUS_OUTLINE_CLASSES);
    expect(fitting).toHaveAttribute("tabindex", "-1");
    expect(fitting).toHaveClass("outline-none");
    for (const className of FOCUS_OUTLINE_CLASSES) {
      expect(fitting).not.toHaveClass(className);
    }
  });
});
