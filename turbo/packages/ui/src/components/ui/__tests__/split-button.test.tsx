import { useState } from "react";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";

import { DropdownMenuItem } from "../dropdown-menu";
import { SplitButton } from "../split-button";

/** Reports the last action that ran, and stays pending once one has. */
function Approval({ disabled = false }: { disabled?: boolean }) {
  const [ran, setRan] = useState("nothing");
  return (
    <>
      <SplitButton
        disabled={disabled}
        pending={ran !== "nothing"}
        menuLabel="More options"
        menu={
          <DropdownMenuItem
            onClick={() => {
              setRan("always");
            }}
          >
            Always allow
          </DropdownMenuItem>
        }
        onClick={() => {
          setRan("once");
        }}
      >
        Allow once
      </SplitButton>
      <output>{ran}</output>
    </>
  );
}

function half(name: string) {
  return screen.getByRole("button", { name });
}

describe("SplitButton", () => {
  it("runs the usual action from the label without opening the menu", async () => {
    render(<Approval />);
    await userEvent.click(half("Allow once"));
    expect(screen.getByRole("status")).toHaveTextContent("once");
    expect(screen.queryByRole("menu")).toBeNull();
  });

  it("closes on Escape without running anything and returns focus", async () => {
    render(<Approval />);
    await userEvent.tab();
    expect(half("Allow once")).toHaveFocus();
    await userEvent.tab();
    const more = half("More options");
    expect(more).toHaveFocus();
    expect(more).toHaveAttribute("aria-haspopup", "menu");
    await userEvent.keyboard("{Enter}");
    await screen.findByRole("menu");
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      expect(screen.queryByRole("menu")).toBeNull();
    });
    expect(more).toHaveFocus();
    expect(screen.getByRole("status")).toHaveTextContent("nothing");
  });

  it("runs a picked alternative at once and keeps focus while it is pending", async () => {
    render(<Approval />);
    half("More options").focus();
    await userEvent.keyboard("{Enter}");
    const menu = await screen.findByRole("menu");
    await waitFor(() => {
      expect(within(menu).getByRole("menuitem")).toHaveFocus();
    });
    await userEvent.keyboard("{Enter}");
    expect(screen.getByRole("status")).toHaveTextContent("always");
    await waitFor(() => {
      expect(half("More options")).toHaveFocus();
    });
    expect(half("Allow once")).toHaveAttribute("aria-busy", "true");

    // Neither half answers a second time.
    await userEvent.click(half("Allow once"));
    await userEvent.keyboard("{Enter}");
    expect(screen.queryByRole("menu")).toBeNull();
    expect(screen.getByRole("status")).toHaveTextContent("always");
  });

  it("disables both halves together", () => {
    render(<Approval disabled />);
    expect(half("Allow once")).toBeDisabled();
    expect(half("More options")).toBeDisabled();
  });
});
