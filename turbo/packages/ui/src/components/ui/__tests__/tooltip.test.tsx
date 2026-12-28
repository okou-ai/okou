import { createRef } from "react";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { Button } from "../button";
import { DeferredIconButton } from "../icon-button";
import { Dialog, DialogContent, DialogTitle, DialogTrigger } from "../dialog";
import {
  Tooltip,
  SharedTooltipProvider,
  TooltipHint,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "../tooltip";

describe("Tooltip", () => {
  it("preserves a non-button host, its ref, and its accessible description", async () => {
    const user = userEvent.setup();
    const hostRef = createRef<HTMLSpanElement>();
    const { container } = render(
      <TooltipProvider>
        <Tooltip>
          <TooltipTrigger
            aria-describedby="remaining-credits"
            render={
              <span ref={hostRef} tabIndex={0}>
                Usage
              </span>
            }
          />
          <TooltipContent role="tooltip" id="remaining-credits">
            Remaining API credits
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>,
    );

    const trigger = screen.getByText("Usage");
    expect(trigger.tagName).toBe("SPAN");
    expect(container.firstElementChild).toBe(trigger);
    expect(hostRef.current).toBe(trigger);
    expect(trigger).not.toHaveAttribute("role");

    await user.hover(trigger);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Remaining API credits",
    );
    expect(trigger).toHaveAccessibleDescription("Remaining API credits");
    await user.unhover(trigger);
    await waitFor(() => {
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });

    await user.tab();
    expect(trigger).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toBeInTheDocument();
  });

  it("merges button actions once and retains disabled loading semantics", async () => {
    const user = userEvent.setup();
    const onTriggerClick = vi.fn();
    const onButtonClick = vi.fn();
    function Action({ loading = false }: { loading?: boolean }) {
      return (
        <TooltipProvider>
          <Tooltip>
            <TooltipTrigger
              onClick={onTriggerClick}
              render={
                <Button
                  disabled={loading}
                  aria-busy={loading}
                  aria-label="Run report"
                  onClick={onButtonClick}
                >
                  Run
                </Button>
              }
            />
            <TooltipContent>Generate a report</TooltipContent>
          </Tooltip>
        </TooltipProvider>
      );
    }
    const { rerender } = render(<Action />);
    const trigger = screen.getByRole("button", { name: "Run report" });

    await user.click(trigger);
    expect(onButtonClick).toHaveBeenCalledTimes(1);
    expect(onTriggerClick).toHaveBeenCalledTimes(1);
    await user.keyboard("{Enter}");
    expect(onButtonClick).toHaveBeenCalledTimes(2);
    expect(onTriggerClick).toHaveBeenCalledTimes(2);
    await user.keyboard(" ");
    expect(onButtonClick).toHaveBeenCalledTimes(3);
    expect(onTriggerClick).toHaveBeenCalledTimes(3);

    rerender(<Action loading />);
    expect(trigger).toBeDisabled();
    expect(trigger).toHaveAttribute("aria-busy", "true");
    await user.click(trigger);
    await user.keyboard("{Enter} ");
    expect(onButtonClick).toHaveBeenCalledTimes(3);
    expect(onTriggerClick).toHaveBeenCalledTimes(3);
  });
});

describe("SharedTooltipProvider", () => {
  it("follows the focused button, updates the active label and dismisses on Escape", async () => {
    const user = userEvent.setup();
    const ref = createRef<HTMLButtonElement>();
    function Actions({ copied = false }: { copied?: boolean }) {
      return (
        <SharedTooltipProvider>
          <Button showTooltip aria-label="Share" ref={ref}>
            Share link
          </Button>
          <TooltipHint role="tooltip" render={<button>Copy</button>}>
            {copied ? "Copied" : "Copy message"}
          </TooltipHint>
        </SharedTooltipProvider>
      );
    }
    const { rerender } = render(<Actions />);
    await user.tab();
    expect(ref.current).toHaveFocus();
    expect(ref.current).toHaveAccessibleName("Share");
    expect(await screen.findByText("Share")).toBeVisible();
    await user.tab();
    const copy = screen.getByRole("button", { name: "Copy" });
    expect(copy).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Copy message",
    );
    expect(screen.queryByText("Share")).not.toBeInTheDocument();
    rerender(<Actions copied />);
    expect(await screen.findByText("Copied")).toBeVisible();
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });
    expect(copy).toHaveFocus();
  });

  it("clears a removed trigger and still shows the hint for a disabled control", async () => {
    const user = userEvent.setup();
    function Actions({ showFirst }: { showFirst: boolean }) {
      return (
        <SharedTooltipProvider>
          {showFirst && (
            <TooltipHint delay={0} render={<button>First</button>}>
              First message
            </TooltipHint>
          )}
          <Button showTooltip disabled aria-label="Upload unavailable">
            Upload
          </Button>
        </SharedTooltipProvider>
      );
    }
    const { rerender } = render(<Actions showFirst />);
    await user.hover(screen.getByText("First"));
    expect(await screen.findByText("First message")).toBeVisible();
    rerender(<Actions showFirst={false} />);
    await waitFor(() => {
      expect(screen.queryByText("First message")).not.toBeInTheDocument();
    });
    const upload = screen.getByRole("button", { name: "Upload unavailable" });
    expect(upload).toBeDisabled();
    await user.hover(upload);
    expect(await screen.findByText("Upload unavailable")).toBeVisible();
  });

  it("dismisses the active hint when its trigger becomes disabled", async () => {
    const user = userEvent.setup();
    function Action({ disabled }: { disabled: boolean }) {
      return (
        <SharedTooltipProvider>
          <TooltipHint
            delay={0}
            disabled={disabled}
            render={<button disabled={disabled}>Save</button>}
          >
            Save changes
          </TooltipHint>
        </SharedTooltipProvider>
      );
    }
    const { rerender } = render(<Action disabled={false} />);
    const save = screen.getByText("Save");
    await user.hover(save);
    expect(await screen.findByText("Save changes")).toBeVisible();
    rerender(<Action disabled />);
    await waitFor(() => {
      expect(screen.queryByText("Save changes")).not.toBeInTheDocument();
    });
    expect(save).toBeDisabled();
  });

  it("keeps hints in the dialog portal and returns focus when the dialog closes", async () => {
    const user = userEvent.setup();
    render(
      <SharedTooltipProvider>
        <Dialog>
          <DialogTrigger>Settings</DialogTrigger>
          <DialogContent aria-describedby={undefined}>
            <DialogTitle>Preferences</DialogTitle>
            <TooltipHint delay={0} render={<button>Rename</button>}>
              Rename workspace
            </TooltipHint>
          </DialogContent>
        </Dialog>
      </SharedTooltipProvider>,
    );
    const settings = screen.getByRole("button", { name: "Settings" });
    await user.click(settings);
    const dialog = await screen.findByRole("dialog");
    await user.hover(screen.getByText("Rename"));
    const hint = await screen.findByText("Rename workspace");
    expect(dialog.closest("[data-base-ui-portal]")).toContainElement(hint);
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(hint).not.toBeInTheDocument();
    });
    expect(dialog).toBeVisible();
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(settings).toHaveFocus();
    });
  });
});

describe("DeferredIconButton", () => {
  it("stays a plain native button while idle, shows its tooltip on hover or keyboard focus, and ignores touch hover", async () => {
    const user = userEvent.setup();
    const onClick = vi.fn();
    const { container } = render(
      <DeferredIconButton
        aria-label="Preview template Deck"
        title="Native tooltip"
        onClick={onClick}
      >
        <span>Eye</span>
      </DeferredIconButton>,
    );

    const button = screen.getByRole("button", {
      name: "Preview template Deck",
    });
    expect(button).not.toHaveAttribute("title");
    expect(container.querySelector('[data-slot="tooltip-trigger"]')).toBeNull();
    expect(screen.queryByRole("tooltip")).toBeNull();

    // Touch pointer enter must not mount a tooltip.
    await user.pointer([{ target: button, keys: "[TouchA>]" }]);
    expect(screen.queryByRole("tooltip")).toBeNull();

    // Mouse hover mounts the tooltip after the delay and unmounts on leave.
    await user.hover(button);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Preview template Deck",
    );
    await user.unhover(button);
    await waitFor(() => {
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });

    // Keyboard focus shows the tooltip and keeps the same button focused; Escape dismisses it.
    await user.tab();
    expect(button).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Preview template Deck",
    );
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });
    expect(button).toHaveFocus();

    await user.click(button);
    expect(onClick).toHaveBeenCalledTimes(1);
  });
});
