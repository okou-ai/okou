export function networkQuality(ms: number) {
  if (ms < 100) return "fast";
  return ms >= 200 ? "slow" : "fair";
}
