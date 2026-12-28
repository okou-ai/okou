import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { CopyLinkHoverCard } from "../copy-link-hover-card";

describe("CopyLinkHoverCard", () => {
  it("moves keyboard Tab through the portaled copy action and continues to the next link", async () => {
    const user = userEvent.setup();
    const href = "https://example.org/ride?day=sat#join";
    render(
      <div>
        <CopyLinkHoverCard
          trigger={
            <a href={href} target="_blank" rel="noopener noreferrer">
              Sign up
            </a>
          }
          href={href}
          copyLabel="Copy link"
          copiedLabel="Copied"
          manualLabel="Copy manually"
        />
        <a href="https://example.org/map">Read the route</a>
      </div>,
    );

    const first = screen.getByRole("link", { name: "Sign up" });
    const next = screen.getByRole("link", { name: "Read the route" });

    first.focus();
    const copyButton = await screen.findByRole("button", { name: "Copy link" });

    await user.tab();
    expect(copyButton).toHaveFocus();

    await user.tab({ shift: true });
    expect(first).toHaveFocus();

    await user.tab();
    expect(copyButton).toHaveFocus();

    await user.tab();
    expect(next).toHaveFocus();
  });
});
