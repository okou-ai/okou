import type { ComponentLogger, Logger } from "@libp2p/interface";

// libp2p's browser logger reads debug patterns from localStorage and prints
// connection details. The iOS viewport has neither browser debug settings nor
// a safe destination for transport payloads. Surface only typed phases to Swift.
export function logger(): Logger {
  const discard = () => undefined;
  return Object.assign(discard, {
    enabled: false,
    trace: discard,
    error: discard,
    newScope: logger,
  });
}

export function defaultLogger(): ComponentLogger {
  return { forComponent: logger };
}
