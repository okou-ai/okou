import { vi } from "vitest";

// Only the upstream process is simulated. Exercise the CLI's stdin protocol.
export function pluginInput(
  type: string,
  request: unknown,
  capability = "command.run",
) {
  const bytes = Buffer.from(
    JSON.stringify({
      protocol: "agent-browser.plugin.v1",
      capability,
      type,
      request,
    }),
  );
  return vi
    .spyOn(process.stdin, Symbol.asyncIterator)
    .mockImplementationOnce(async function* () {
      yield bytes.subarray(0, 7);
      yield bytes.subarray(7);
      return undefined;
    });
}
