import { readFileSync } from "node:fs";
import { expect, test } from "vitest";
import { array, object, record, string, unknown } from "zod";
import {
  invoiceGrantMetadata,
  invoiceGrantPrices,
} from "../billing-invoice-grants";

test("publishes every registered Stripe invoice price role and settlement metadata field", () => {
  const documentation = new URL(
    "../../../../../../docs/billing/stripe-contract.md",
    import.meta.url,
  );
  const block =
    /^```json invoice-contract-fixtures\r?\n([\s\S]*?)\r?\n```$/m.exec(
      readFileSync(documentation, "utf8"),
    );
  if (!block?.[1]) {
    throw new Error(
      "Missing invoice-contract-fixtures in docs/billing/stripe-contract.md",
    );
  }
  const fixtures = object({
    catalog: record(string(), unknown()),
    metadata: array(string()),
  }).parse(JSON.parse(block[1]));
  expect(fixtures.catalog).toStrictEqual(invoiceGrantPrices);
  expect(new Set(fixtures.metadata)).toStrictEqual(
    new Set(Object.keys(invoiceGrantMetadata.shape)),
  );
});
