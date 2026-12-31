import { describe, expect, it } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { CopyLinkHoverCard } from "../copy-link-hover-card";

describe("CopyLinkHoverCard", () => {
  it("shows the host and trailing path while copying the full destination from the preview or button", async () => {
    const user = userEvent.setup();
    const href =
      "https://example.org/team/project/issues/60508?filter=open&sort=updated#discussion";
    render(
      <CopyLinkHoverCard
        trigger={<a href={href}>Issue</a>}
        href={href}
        copyLabel="Copy link"
        copiedLabel="Copied"
        manualLabel="Copy manually"
      />,
    );

    await user.hover(screen.getByRole("link", { name: "Issue" }));
    const preview = await screen.findByTitle(href);
    expect(preview).toHaveTextContent("example.org/…/issues/60508");

    const clipboardData = new DataTransfer();
    fireEvent.copy(preview, { clipboardData });
    expect(clipboardData.getData("text/plain")).toBe(href);

    await user.click(screen.getByRole("button", { name: "Copy link" }));
    expect(await navigator.clipboard.readText()).toBe(href);
    expect(screen.getByRole("button", { name: "Copied" })).toBeInTheDocument();
  });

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
