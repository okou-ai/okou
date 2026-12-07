import { act, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ScrollArea, ScrollBar } from "../scroll-area";

const ROOT_FOCUS_OVERLAY_CLASSES = [
  "after:pointer-events-none",
  "after:absolute",
  "after:inset-0",
  "after:z-10",
  "after:hidden",
  "after:rounded-[inherit]",
  "after:ring-2",
  "after:ring-inset",
  "after:ring-ring",
  "has-[>[data-slot=scroll-area-viewport][data-focus-ring]:not([tabindex='-1']):focus-visible]:after:block",
];

afterEach(() => {
  vi.restoreAllMocks();
});

async function flushMicrotasks() {
  await act(async () => {
    await Promise.resolve();
  });
}

describe("ScrollArea", () => {
  it("renders the overlay focus ring selector on Root instead of an inset outline on Viewport", async () => {
    render(
      <ScrollArea.Root data-testid="root">
        <ScrollArea.Viewport data-testid="viewport" tabIndex={0}>
          <ScrollArea.Content>Sidebar list</ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>,
    );
    await flushMicrotasks();

    const root = screen.getByTestId("root");
    const viewport = screen.getByTestId("viewport");
    expect(root).toHaveClass(...ROOT_FOCUS_OVERLAY_CLASSES);
    expect(viewport).toHaveAttribute("tabindex", "0");
    expect(viewport).toHaveAttribute("data-focus-ring", "");
    expect(viewport).toHaveClass("outline-none");
    expect(viewport).not.toHaveClass("focus-visible:-outline-offset-2");
  });

  it("omits data-focus-ring when tabIndex is -1", async () => {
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
    expect(viewport).not.toHaveAttribute("data-focus-ring");
    expect(viewport).toHaveClass("outline-none");
  });

  it("omits Base UI's tabIndex and data-focus-ring when focusable is false", async () => {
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
    expect(viewport).not.toHaveAttribute("data-focus-ring");
    expect(viewport).toHaveClass("outline-none");
  });

  it("omits Base UI's tabIndex while keeping data-focus-ring when focusable is native", async () => {
    render(
      <ScrollArea.Root>
        <ScrollArea.Viewport data-testid="viewport" focusable="native">
          <ScrollArea.Content>Wide Markdown table</ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar orientation="horizontal" />
      </ScrollArea.Root>,
    );
    await flushMicrotasks();

    const viewport = screen.getByTestId("viewport");
    Object.defineProperties(viewport, {
      clientHeight: { configurable: true, value: 100 },
      scrollHeight: { configurable: true, value: 100 },
      clientWidth: { configurable: true, value: 200 },
      scrollWidth: { configurable: true, value: 500 },
    });
    fireEvent.scroll(viewport);
    await flushMicrotasks();

    expect(viewport).not.toHaveAttribute("tabindex");
    expect(viewport).toHaveAttribute("data-focus-ring", "");
    expect(viewport).toHaveClass("outline-none");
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
    expect(overflowing).toHaveAttribute("data-focus-ring", "");
    expect(fitting).toHaveAttribute("tabindex", "-1");
    expect(fitting).toHaveAttribute("data-focus-ring", "");
  });
});
