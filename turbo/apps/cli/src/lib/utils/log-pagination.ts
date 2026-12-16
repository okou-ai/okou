export function parseBoundedLogCount(value: string, max: number): number {
  const trimmed = value.trim();
  if (!/^\d+$/.test(trimmed)) {
    throw new Error(`--limit must be between 1 and ${max}`);
  }

  const count = Number(trimmed);
  if (!Number.isSafeInteger(count) || count < 1 || count > max) {
    throw new Error(`--limit must be between 1 and ${max}`);
  }

  return count;
}
