import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import {
  AttachmentError,
  AttachmentFile,
  AttachmentMedia,
  AttachmentRemove,
  AttachmentRetry,
  AttachmentRow,
  AttachmentTile,
} from "../attachment";

describe("AttachmentMedia", () => {
  it("opens the picture it names", async () => {
    const onOpen = vi.fn();
    render(
      <AttachmentMedia aria-label="Open cat.png" onClick={onOpen}>
        <img src="/cat.png" alt="" />
      </AttachmentMedia>,
    );

    const media = screen.getByRole("button", { name: "Open cat.png" });
    expect(media).toHaveAttribute("aria-busy", "false");
    await userEvent.click(media);
    expect(onOpen).toHaveBeenCalledOnce();
  });

  it("reports its upload", () => {
    render(
      <AttachmentMedia
        aria-label="Open cat.png"
        progress={{ label: "Loading cat.png", percent: 40 }}
        disabled
      />,
    );

    expect(
      screen.getByRole("button", { name: "Open cat.png" }),
    ).toHaveAttribute("aria-busy", "true");
    expect(
      screen.getByRole("progressbar", { name: "Loading cat.png" }),
    ).toHaveAttribute("aria-valuenow", "40");
  });
});

describe("AttachmentFile", () => {
  it("keeps its name while the upload replaces the type with a percentage", () => {
    const { rerender } = render(
      <AttachmentFile
        name="report.pdf"
        icon={<svg />}
        detail="PDF"
        progress={{ label: "Loading report.pdf", percent: 41.6 }}
      />,
    );

    expect(screen.getByText("report.pdf")).toBeInTheDocument();
    expect(screen.getByText("42%")).toBeInTheDocument();
    expect(screen.queryByText("PDF")).not.toBeInTheDocument();

    rerender(<AttachmentFile name="report.pdf" icon={<svg />} detail="PDF" />);

    expect(screen.getByText("report.pdf")).toBeInTheDocument();
    expect(screen.getByText("PDF")).toBeInTheDocument();
    expect(screen.queryByRole("progressbar")).not.toBeInTheDocument();
  });
});

describe("a failed attachment", () => {
  it("runs the upload again and still says which file failed", async () => {
    const onRetry = vi.fn();
    render(
      <AttachmentRetry name="report.pdf" label="Retry" onClick={onRetry} />,
    );

    expect(screen.getByText("report.pdf")).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Retry report.pdf" }),
    );
    expect(onRetry).toHaveBeenCalledOnce();
  });

  it("can be taken off the message", async () => {
    const onRemove = vi.fn();
    render(
      <AttachmentTile>
        <AttachmentError>report.pdf is no longer available</AttachmentError>
        <AttachmentRemove
          on="file"
          aria-label="Remove report.pdf"
          onClick={onRemove}
        />
      </AttachmentTile>,
    );

    expect(
      screen.getByText("report.pdf is no longer available"),
    ).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Remove report.pdf" }),
    );
    expect(onRemove).toHaveBeenCalledOnce();
  });
});

describe("AttachmentRow", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  function row(names: string[]) {
    return (
      <AttachmentRow data-testid="row">
        {names.map((name) => {
          return (
            <AttachmentFile key={name} name={name} icon={null} detail="" />
          );
        })}
      </AttachmentRow>
    );
  }

  it("scrolls to an item added to it, and stays put when one is removed", () => {
    vi.spyOn(Element.prototype, "scrollWidth", "get").mockReturnValue(900);
    const { rerender } = render(row(["a.pdf", "b.pdf"]));
    const element = screen
      .getByTestId("row")
      .closest("[data-slot=scroll-area-viewport]")!;
    expect(element.scrollLeft).toBe(0);

    rerender(row(["a.pdf", "b.pdf", "c.pdf"]));
    expect(element.scrollLeft).toBe(900);

    element.scrollLeft = 120;
    rerender(row(["a.pdf", "c.pdf"]));
    expect(element.scrollLeft).toBe(120);
  });
});
