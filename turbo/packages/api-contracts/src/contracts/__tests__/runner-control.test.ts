import { expect, it } from "vitest";
import {
  runnerActiveInputSchema,
  runnerBrowserInvalidateSchema,
  runnerCancelSchema,
  runnerConnectorRuntimeWakeSchema,
  runnerControlResultSchema,
} from "../runner-control";
import fixtures from "./fixtures/runner-control.json";

it.each([
  { path: "cancel", schema: runnerCancelSchema, cases: fixtures.cancel },
  {
    path: "active-input",
    schema: runnerActiveInputSchema,
    cases: fixtures["active-input"],
  },
  {
    path: "browser/invalidate",
    schema: runnerBrowserInvalidateSchema,
    cases: fixtures["browser/invalidate"],
  },
  {
    path: "connector-runtime/wake",
    schema: runnerConnectorRuntimeWakeSchema,
    cases: fixtures["connector-runtime/wake"],
  },
])("agrees with Runner on $path payloads", ({ schema, cases }) => {
  for (const body of cases.valid) {
    expect(schema.parse(body)).toEqual(body);
  }
  for (const body of cases.invalid) {
    expect(schema.safeParse(body).success).toBe(false);
  }
});

it("bounds each axis and the product of a wake batch", () => {
  const batch = (runs: number, targets: number) => {
    return {
      runIds: Array.from({ length: runs }, () => {
        return crypto.randomUUID();
      }),
      targets: Array.from({ length: targets }, (_, i) => {
        return {
          kind: "builtin",
          connectorSlug: `connector-${i}`,
        };
      }),
    };
  };
  expect(
    runnerConnectorRuntimeWakeSchema.safeParse(batch(128, 8)).success,
  ).toBe(true);
  expect(
    runnerConnectorRuntimeWakeSchema.safeParse(batch(129, 1)).success,
  ).toBe(false);
  expect(
    runnerConnectorRuntimeWakeSchema.safeParse(batch(4, 256)).success,
  ).toBe(true);
  expect(
    runnerConnectorRuntimeWakeSchema.safeParse(batch(1, 257)).success,
  ).toBe(false);
  expect(
    runnerConnectorRuntimeWakeSchema.safeParse(batch(5, 256)).success,
  ).toBe(false);
});

it("distinguishes complete admission from a partial retry", () => {
  const id = crypto.randomUUID();
  for (const unresolvedRunIds of [[], [id]]) {
    expect(runnerControlResultSchema.parse({ unresolvedRunIds })).toEqual({
      unresolvedRunIds,
    });
  }
  expect(
    runnerControlResultSchema.safeParse({ unresolvedRunIds: [id, id] }).success,
  ).toBe(false);
});
