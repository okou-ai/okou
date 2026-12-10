import type { SpawnOptions } from "node:child_process";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { browserCommand } from "../index";

const helper = vi.hoisted(() => {
  return { response: Buffer.alloc(0), exit: 0 };
});

vi.mock("node:child_process", async (importOriginal) => {
  const original = await importOriginal<typeof import("node:child_process")>();
  return {
    ...original,
    spawn(program: string, args: string[], options: SpawnOptions) {
      expect(program).toBe("/usr/local/bin/runner-rpc-client");
      expect(args).toEqual([]);
      const script = `
        const input = JSON.parse(require("node:fs").readFileSync(0, "utf8"));
        if (input.version !== 1 || input.method !== "browser.diagnose" || Object.keys(input.params).length !== 0)
          process.exit(2);
        process.stdout.write(Buffer.from(process.argv[1], "base64"));
        process.exitCode = Number(process.argv[2]);
      `;
      return original.spawn(
        process.execPath,
        ["-e", script, helper.response.toString("base64"), String(helper.exit)],
        options,
      );
    },
  };
});

const lastExit = {
  instanceId: "d0000000-0000-4000-a000-000000000010",
  reason: "upstream-socket-closed",
  closeCode: 1012,
  closedAt: "2026-11-26T00:18:56.406Z",
};

function result(data: unknown): string {
  return JSON.stringify({ type: "result", data });
}

describe("okou browser diagnose", () => {
  beforeEach(() => {
    helper.exit = 0;
    vi.spyOn(console, "log").mockImplementation(() => {});
    vi.spyOn(console, "error").mockImplementation(() => {});
    vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("command failed");
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  function diagnose() {
    return browserCommand.parseAsync(["diagnose", "--json"], { from: "user" });
  }

  it.each([lastExit, null])(
    "renders a valid Runner record or a confirmed empty result (%j)",
    async (lastProxyExit) => {
      helper.response = Buffer.from(result({ ok: true, lastProxyExit }) + "\n");
      await diagnose();
      const printed = vi.mocked(console.log).mock.lastCall?.[0];
      expect(JSON.parse(String(printed))).toEqual({ lastProxyExit });
    },
  );

  it("reports transport failures instead of emitting an empty result", async () => {
    helper.response = Buffer.from(
      '{"type":"error","code":"unavailable","delivery":"not_dispatched"}\n',
    );
    helper.exit = 1;
    await expect(diagnose()).rejects.toThrow("command failed");
    expect(console.log).not.toHaveBeenCalled();
    expect(console.error).toHaveBeenCalledWith(
      expect.stringContaining("unavailable"),
    );
  });

  const valid = result({ ok: true, lastProxyExit: null });
  it.each([
    {
      name: "secret-bearing extra fields",
      bytes: Buffer.from(
        result({
          ok: true,
          lastProxyExit: { ...lastExit, url: "private-url" },
        }) + "\n",
      ),
      exit: 0,
    },
    { name: "missing newline", bytes: Buffer.from(valid), exit: 0 },
    {
      name: "multiple records",
      bytes: Buffer.from(valid + "\n" + valid + "\n"),
      exit: 0,
    },
    {
      name: "success record with nonzero exit",
      bytes: Buffer.from(valid + "\n"),
      exit: 1,
    },
    {
      name: "malformed UTF-8",
      bytes: Buffer.concat([Buffer.from(valid), Buffer.from([0xff, 0x0a])]),
      exit: 0,
    },
    {
      name: "oversized response",
      bytes: Buffer.from(" ".repeat(24 * 1024) + valid + "\n"),
      exit: 0,
    },
  ])("fails closed on $name", async ({ bytes, exit }) => {
    helper.response = bytes;
    helper.exit = exit;
    await expect(diagnose()).rejects.toThrow("command failed");
    expect(console.log).not.toHaveBeenCalled();
    expect(console.error).toHaveBeenCalledWith(
      expect.stringContaining("protocol"),
    );
    expect(vi.mocked(console.error).mock.calls.flat().join("\n")).not.toContain(
      "private-url",
    );
  });
});
