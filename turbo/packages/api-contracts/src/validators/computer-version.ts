export const MAX_COMPUTER_UPDATES = 128;

export const stableComputerVersion = /^\d+\.\d+\.\d+$/u;

export function hasComputerUpdate(
  version: string,
  latest: string | null | undefined,
) {
  if (
    !latest ||
    !stableComputerVersion.test(version) ||
    !stableComputerVersion.test(latest)
  ) {
    return false;
  }
  const installed = version.split(".").map(Number);
  const available = latest.split(".").map(Number);
  for (const [index, part] of installed.entries()) {
    const next = available[index];
    if (next !== undefined && next !== part) {
      return next > part;
    }
  }
  return false;
}
