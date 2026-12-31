import { render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { ListGroup, ListRow } from "../list-group";

describe("ListGroup", () => {
  it("names its region by its title and holds its rows", () => {
    render(
      <ListGroup title="Appearance" description="How the app looks" level={2}>
        <ListRow title="Theme" description="Light or dark">
          <button type="button">Dark</button>
        </ListRow>
      </ListGroup>,
    );

    const group = screen.getByRole("region", { name: "Appearance" });
    expect(
      within(group).getByRole("heading", { level: 2, name: "Appearance" }),
    ).toBeInTheDocument();
    expect(within(group).getByText("Light or dark")).toBeInTheDocument();
    expect(
      within(group).getByRole("button", { name: "Dark" }),
    ).toBeInTheDocument();
  });

  it("lets a marked row take focus", () => {
    render(
      <ListGroup label="Appearance">
        <ListRow data-testid="row" title="Color" marker={<span />} />
      </ListGroup>,
    );

    const row = screen.getByTestId("row");
    expect(row).toHaveAttribute("tabindex", "-1");
    row.focus();
    expect(row).toHaveFocus();
  });
});
