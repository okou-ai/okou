import { readFileSync } from "node:fs";
import {
  invoiceGrantMetadata,
  invoiceGrantPrices,
} from "@okouai/api-contracts/contracts/billing-invoice-grants";
import { expect, test } from "vitest";
import {
  array,
  literal,
  null as zNull,
  number,
  object,
  record,
  string,
  union,
  unknown,
  enum as zEnum,
} from "zod";

import { testContext } from "../../../__tests__/test-context";
import {
  createInvoiceGrantFixture,
  grantInvoice,
  proPrice,
  teamPrice,
  singleCreditPrice,
  thousandCreditPrice,
} from "./helpers/stripe-invoice-grants";

const context = testContext();
const { workspace, deliver } = createInvoiceGrantFixture(context);

const fixtureSchema = object({
  catalog: record(string(), unknown()),
  metadata: array(string()),
  examples: array(
    object({
      name: string().min(1),
      priceRole: string().min(1),
      quantity: number(),
      metadata: record(string(), string()),
      expected: union([
        object({ kind: literal("plan"), tier: zEnum(["pro", "team"]) }),
        object({
          kind: zEnum(["credits", "usagePackCredits"]),
          credits: number(),
        }),
        zNull(),
      ]),
    }),
  ).nonempty(),
});

function readFixtures() {
  const documentation = new URL(
    "../../../../../../../docs/billing/stripe-contract.md",
    import.meta.url,
  );
  const md = readFileSync(documentation, "utf8");
  const block =
    /^```json invoice-contract-fixtures\r?\n([\s\S]*?)\r?\n```$/m.exec(md);
  if (!block?.[1]) {
    throw new Error(
      "Missing invoice-contract-fixtures in docs/billing/stripe-contract.md",
    );
  }
  return fixtureSchema.parse(JSON.parse(block[1]));
}
const fixtures = readFixtures();
const prices = {
  OKOU_PRICE_PLAN_GRANT_PRO: proPrice,
  OKOU_PRICE_PLAN_GRANT_TEAM: teamPrice,
  OKOU_PRICE_CREDIT_SINGLE: singleCreditPrice,
  OKOU_PRICE_CUSTOM_CREDIT_UNIT: thousandCreditPrice,
} satisfies Record<keyof typeof invoiceGrantPrices, string>;

test("publishes every registered Stripe invoice price role and settlement metadata field", () => {
  expect(fixtures.catalog).toStrictEqual(invoiceGrantPrices);
  expect(new Set(fixtures.metadata)).toStrictEqual(
    new Set(Object.keys(invoiceGrantMetadata.shape)),
  );
});

test.each(fixtures.examples)(
  "settles the documented Stripe invoice example: $name",
  async (example) => {
    const w = await workspace();
    const orgBefore = await w.status();
    const memberBefore = await w.credits();
    const metadata = {
      ...example.metadata,
      ...(example.metadata.orgId === "org_contract" ? { orgId: w.orgId } : {}),
      ...(example.metadata.userId === "user_contract"
        ? { userId: w.admin.userId }
        : {}),
    };
    const price =
      Object.entries(prices).find(([key]) => {
        return key === example.priceRole;
      })?.[1] ?? "price_unregistered";
    await deliver(
      "invoice.paid",
      grantInvoice(w.customer, price, example.quantity, metadata),
    );
    const org = await w.status();
    const member = await w.credits();
    const outcome = example.expected;
    if (outcome?.kind === "plan") {
      expect(org).toMatchObject({
        tier: outcome.tier,
        credits: orgBefore.credits,
        hasSubscription: false,
      });
      expect(member).toStrictEqual(memberBefore);
    } else if (outcome?.kind === "credits") {
      expect(org).toMatchObject({
        tier: orgBefore.tier,
        credits: orgBefore.credits + outcome.credits,
      });
      expect(member).toStrictEqual(memberBefore);
    } else if (outcome?.kind === "usagePackCredits") {
      expect(org).toStrictEqual(orgBefore);
      expect(member.bonusCredits).toBe(
        memberBefore.bonusCredits + outcome.credits,
      );
    } else {
      expect(org).toStrictEqual(orgBefore);
      expect(member).toStrictEqual(memberBefore);
    }
  },
);
