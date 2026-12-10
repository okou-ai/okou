import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { browserCommand } from "../index";

const driver = vi.hoisted(() => {
  return vi.fn();
});
vi.mock("node:child_process", async (importOriginal) => {
  const original = await importOriginal<typeof import("node:child_process")>();
  return { ...original, spawnSync: driver };
});

describe("Browser safe tab commands", () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  const exit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  let selected: string;
  let tabs: { tabId: string; targetId: string; url: string }[];
  const output = () => {
    return log.mock.calls.flat().join("\n");
  };
  const result = (data: unknown) => {
    return {
      status: 0,
      stdout: JSON.stringify({ success: true, data }),
      stderr: "",
    };
  };
  const run = (...args: string[]) => {
    return browserCommand.parseAsync(["node", "okou", ...args, "--json"]);
  };

  beforeEach(() => {
    selected = "AAAA";
    tabs = [
      {
        tabId: "t1",
        targetId: "AAAA",
        url: "https://user:password@example.test/inbox?token=private-oauth#fragment",
      },
      {
        tabId: "t2",
        targetId: "BBBB",
        url: "https://example.test/another?private-value=yes",
      },
    ];
    driver.mockImplementation((_file: string, args: string[]) => {
      const at = args.indexOf("tab");
      if (args[at + 1] !== "list")
        selected =
          tabs.find((tab) => {
            return tab.tabId === args[at + 1];
          })?.targetId ?? selected;
      return result({
        tabs: tabs.map((tab) => {
          return {
            ...tab,
            active: tab.targetId === selected,
            title: "private-title",
          };
        }),
      });
    });
  });

  afterEach(() => {
    log.mockClear();
    error.mockClear();
    exit.mockClear();
    driver.mockReset();
  });

  it("lists current scoped driver tabs using only safe origins", async () => {
    await run("tab", "list");
    expect(JSON.parse(output())).toStrictEqual({
      tabs: [
        { id: "t1", origin: "https://example.test", active: true },
        { id: "t2", origin: "https://example.test", active: false },
      ],
    });
    expect(output()).not.toMatch(/private|password|title|fragment/u);
  });

  it("selects and verifies a fresh driver tab without printing page details", async () => {
    await run("tab", "select", "t2");
    expect(selected).toBe("BBBB");
    expect(JSON.parse(output())).toStrictEqual({
      tab: { id: "t2", origin: "https://example.test", active: true },
    });
    expect(output()).not.toContain("private");
  });

  it("reports unknown tab selection without private driver output", async () => {
    driver.mockReturnValue({
      status: 1,
      stdout: "private-title",
      stderr: "private-error",
    });
    await expect(run("tab", "select", "t9")).rejects.toThrow(
      "process.exit called",
    );
    expect(error.mock.calls.flat().join("\n")).not.toContain("private");
    expect(output()).toBe("");
  });

  it("prints an empty current inventory", async () => {
    tabs = [];
    await run("tab", "list");
    expect(JSON.parse(output())).toStrictEqual({ tabs: [] });
  });
});
