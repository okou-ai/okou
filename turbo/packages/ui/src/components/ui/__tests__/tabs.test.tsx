import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { Tabs, TabsList, TabsTrigger } from "../tabs";

describe("Tabs", () => {
  it("uses the dedicated segment track token", () => {
    render(
      <Tabs defaultValue="activity">
        <TabsList aria-label="Activity sections">
          <TabsTrigger value="activity">Activity</TabsTrigger>
          <TabsTrigger value="context">Context</TabsTrigger>
        </TabsList>
      </Tabs>,
    );

    expect(
      screen.getByRole("tablist", { name: "Activity sections" }),
    ).toHaveClass("bg-segment-track");
  });

  it.each(["default", "plain"] as const)(
    "lets a caller replace the padding of a %s tab",
    (variant) => {
      render(
        <Tabs defaultValue="home">
          <TabsList variant={variant} aria-label="Open tabs">
            <TabsTrigger value="home" className="px-2 pr-8">
              Home
            </TabsTrigger>
          </TabsList>
        </Tabs>,
      );

      // A variant selector outranks a plain utility, so a leftover `px-*` would
      // take back the space reserved for a close button.
      const padding = [
        ...screen.getByRole("tab", { name: "Home" }).classList,
      ].filter((name) => {
        return /(?:^|:)p[xlr]-/.test(name) && !name.includes("variant=title");
      });
      expect(padding).toStrictEqual(["px-2", "pr-8"]);
    },
  );

  it("draws a title tab without a fill, rule or indicator", () => {
    render(
      <Tabs defaultValue="presentation">
        <TabsList variant="title" indicator aria-label="Create">
          <TabsTrigger value="presentation">Presentation</TabsTrigger>
          <TabsTrigger value="image">Image</TabsTrigger>
        </TabsList>
      </Tabs>,
    );

    const list = screen.getByRole("tablist", { name: "Create" });
    expect(list).toHaveAttribute("data-variant", "title");
    expect(list).toHaveAttribute("data-indicator", "false");
    expect(list).not.toHaveClass("bg-segment-track");
    expect(
      list.querySelector('[data-slot="tabs-indicator"]'),
    ).not.toBeInTheDocument();
    const active = screen.getByRole("tab", { name: "Presentation" });
    expect(active).toHaveClass(
      "group-data-[variant=title]/tabs-list:font-semibold",
    );
    expect(active).not.toHaveClass("data-active:bg-segment-selected");
  });
});
