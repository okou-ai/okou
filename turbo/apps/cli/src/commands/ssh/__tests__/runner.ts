import childProcess, { spawn } from "node:child_process";
import { readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { expect, onTestFinished, vi } from "vitest";
import type { testContext } from "../../../test/cli-context";

// Read all of stdin before replying, so missing EOF cannot pass. Only the
// fixture is executed. Command text is opaque data throughout the exchange.
const helper = `
const fs = require('node:fs');
const [input, output, status] = process.argv.slice(1);
fs.writeFileSync(input, fs.readFileSync(0));
fs.writeFileSync(2,"private-helper-detail");
if (status === "hang") {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0);
} else {
  process.stdout.write(fs.readFileSync(output));
  process.exitCode = Number(status);
}
`;

export function lines(...messages: unknown[]) {
  return Buffer.from(
    messages
      .map((message) => {
        return JSON.stringify(message) + "\n";
      })
      .join(""),
  );
}

type Cli = ReturnType<typeof testContext>;
export async function runner(
  cli: Cli,
  reply: Buffer,
  status: number | "missing" | "hang" = 0,
) {
  const dir = await cli.directory();
  const output = join(dir, "reply");
  const input = join(dir, "request");
  await writeFile(output, reply);
  const launch = childProcess.spawn;
  const children: childProcess.ChildProcess[] = [];
  const closed = new Set<childProcess.ChildProcess>();
  let announce: () => void;
  const ready = new Promise<void>((resolve) => {
    announce = resolve;
  });
  const boundary = vi
    .mocked(spawn)
    .mockImplementation((file, args, options) => {
      if (file !== "/usr/local/bin/runner-rpc-client" || args.length)
        throw new Error("Unexpected executable or helper arguments");
      const child =
        status === "missing"
          ? launch(join(dir, "absent"), [], options)
          : launch(
              process.execPath,
              ["-e", helper, input, output, String(status)],
              options,
            );
      children.push(child);
      child.once("close", () => {
        closed.add(child);
      });
      child.stderr?.once("data", () => {
        announce();
      });
      return child;
    });
  onTestFinished(async () => {
    boundary.mockReset();
    for (const child of children) {
      if (!closed.has(child)) {
        await new Promise<void>((resolve) => {
          child.once("close", () => {
            return resolve();
          });
          child.kill("SIGKILL");
        });
      }
    }
  });
  async function request() {
    expect(boundary).toHaveBeenCalledOnce();
    expect(children).toHaveLength(1);
    expect(closed.size).toBe(1);
    return JSON.parse(await readFile(input, "utf8")) as unknown;
  }
  return { request, ready, children, boundary };
}
