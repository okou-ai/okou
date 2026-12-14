import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { format } from "node:util";
import { Command } from "commander";
import { afterEach, beforeEach, onTestFinished, vi } from "vitest";
import { server } from "../mocks/server";
import { registerRequestedCommand } from "../okou";

class CliExit extends Error {
  constructor(readonly code: number) {
    super(`CLI exited with status ${code}`);
  }
}

// For sequential commands using console output. A new root goes through the
// same lazy registration and capability filtering as a real invocation.
async function runCli(
  args: readonly string[],
  onDiagnostic?: (line: string) => void,
) {
  const argv = ["node", "okou", ...args];
  const stdout: string[] = [];
  const stderr: string[] = [];
  const program = new Command("okou").configureOutput({
    writeOut(text) {
      stdout.push(text);
    },
    writeErr(text) {
      stderr.push(text);
    },
  });
  const diagnostic = (...values: unknown[]) => {
    const line = format(...values);
    stderr.push(line + "\n");
    onDiagnostic?.(line);
  };
  using _log = vi.spyOn(console, "log").mockImplementation((...values) => {
    stdout.push(format(...values) + "\n");
  });
  using _warn = vi.spyOn(console, "warn").mockImplementation(diagnostic);
  using _error = vi.spyOn(console, "error").mockImplementation(diagnostic);
  using _exit = vi.spyOn(process, "exit").mockImplementation((code) => {
    throw new CliExit(Number(code ?? 0));
  });
  // Some commands set an exit status and return normally. Each invocation
  // observes a fresh status even after a failed command in the same test.
  const previous = process.exitCode;
  let code: number;
  process.exitCode = undefined;
  try {
    await registerRequestedCommand(program, argv);
    await program.parseAsync(argv);
    code = Number(process.exitCode ?? 0);
  } catch (failure) {
    if (!(failure instanceof CliExit)) throw failure;
    code = failure.code;
  } finally {
    process.exitCode = previous;
  }
  return { code, stdout: stdout.join(""), stderr: stderr.join("") };
}

async function directory() {
  const dir = await mkdtemp(join(tmpdir(), "okou-cli-"));
  onTestFinished(async () => {
    await rm(dir, { recursive: true, force: true });
  });
  return dir;
}

export function testContext() {
  beforeEach(() => {
    vi.stubEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    vi.stubEnv("OKOU_TOKEN", "cli-fixture");
  });
  afterEach(() => {
    vi.unstubAllEnvs();
  });
  return { runCli, directory, use: server.use.bind(server) };
}
