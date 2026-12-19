import { enum as zEnum, type infer as Infer } from "zod";

export const computerAccessDurationSchema = zEnum([
  "1h",
  "24h",
  "7d",
  "14d",
  "30d",
  "always",
]);

export type ComputerAccessDuration = Infer<typeof computerAccessDurationSchema>;

// Installed clients also support a two-hour grant.
export const computerAccessHours = {
  "1h": 1,
  "2h": 2,
  "24h": 24,
  "7d": 168,
  "14d": 336,
  "30d": 720,
  always: null,
} as const;

// Longer options require an explicit directory policy.
export function accessDurations(values?: readonly string[]) {
  return computerAccessDurationSchema.options.filter((d) => {
    return values ? values.includes(d) : d !== "14d" && d !== "30d";
  });
}
