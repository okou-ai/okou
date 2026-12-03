import { describe, expect, it } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HoverCard, HoverCardContent, HoverCardTrigger } from "../hover-card";

describe("HoverCard", () => {
  it("opens on hover above the trigger link and closes when pointer leaves", async () => {
    const user = userEvent.setup();
    render(
      <div>
        <HoverCard>
          <HoverCardTrigger delay={0} closeDelay={0} href="https://okou.ai">
            Quarterly report
          </HoverCardTrigger>
          <HoverCardContent side="top">
            <p>Quick actions</p>
          </HoverCardContent>
        </HoverCard>
        <button type="button">Outside</button>
      </div>,
    );

    expect(screen.queryByText("Quick actions")).toBeNull();
    const link = screen.getByRole("link", { name: "Quarterly report" });
    await user.hover(link);
    const popup = (await screen.findByText("Quick actions")).closest(
      '[data-slot="hover-card-content"]',
    );
    expect(popup).toBeVisible();
    expect(popup).toHaveAttribute("data-side", "top");

    await user.unhover(link);
    await waitFor(() => {
      expect(screen.queryByText("Quick actions")).toBeNull();
    });
  });

  it("preserves custom anchor rendering and click behavior", async () => {
    const user = userEvent.setup();
    let clicked = 0;
    render(
      <HoverCard>
        <HoverCardTrigger
          delay={0}
          closeDelay={0}
          render={
            <a
              href="https://okou.ai/report"
              onClick={(event) => {
                event.preventDefault();
                clicked += 1;
              }}
            >
              Open report
            </a>
          }
        />
        <HoverCardContent>
          <span>Hover preview</span>
        </HoverCardContent>
      </HoverCard>,
    );

    const link = screen.getByRole("link", { name: "Open report" });
    await user.hover(link);
    await expect(screen.findByText("Hover preview")).resolves.toBeVisible();
    await user.click(link);
    expect(clicked).toBe(1);
  });
});
