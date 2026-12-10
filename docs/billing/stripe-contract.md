# Stripe invoice grants

A signed Stripe invoice can grant a one-time plan or credits. App determines the entitlement from the registered Price on the invoice line. The issuer's name and a gift code have no role in this decision.

## Catalog and recipient

| Price role                      | Stripe configuration               | Entitlement per unit  |
| ------------------------------- | ---------------------------------- | --------------------- |
| `OKOU_PRICE_PLAN_GRANT_PRO`     | One-time Pro grant Price           | One finite Pro grant  |
| `OKOU_PRICE_PLAN_GRANT_TEAM`    | One-time Team grant Price          | One finite Team grant |
| `OKOU_PRICE_CREDIT_SINGLE`      | One-time USD credit Price          | 1 credit              |
| `OKOU_PRICE_CUSTOM_CREDIT_UNIT` | Existing USD credit checkout Price | 1,000 credits         |

Use distinct Price IDs in each Stripe environment. Keep the Price of every unprocessed invoice registered through redelivery. A grant invoice is standalone, with exactly one non-prorated line, one registered Price and a positive integer quantity. Subscription invoices continue through the subscription handlers, including invoices with an extra one-time item. The checkout, renewal, refund and subscription-cancellation protocols still apply to their respective Stripe objects.

Invoice metadata includes `orgId`, which must identify the workspace bound to the Stripe customer. For a workspace without a recorded customer, App can establish the binding using the Stripe customer's own `metadata.orgId`. An existing conflicting binding prevents settlement. Preview issuers also copy their environment and job reference. Keep the recipient, task identity and environment fixed for the life of an invoice.

## Settlement

| Invoice              | Required fields                                                                     | Outcome on `invoice.paid`                                                                                                                                                                                                         |
| -------------------- | ----------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Plan                 | A plan Price, quantity 1, `planExpiresAt` with an ISO 8601 time zone and zero total | Grant through that instant only to an active `limited-free-1` workspace. App rechecks local entitlements, subscription binding and Stripe's active, trialing and past-due main plans. A declined invoice has a permanent receipt. |
| Organization credits | A credit Price and `type=credit_purchase`                                           | Credit the workspace wallet.                                                                                                                                                                                                      |
| Member credits       | A credit Price, `type=credit_purchase` and `userId`                                 | Credit the identified member in the workspace. A paid member purchase records the refundable monetary amount.                                                                                                                     |
| Task credits         | The same credit fields plus `taskKey` and optional `taskInstance`                   | Credit the matching wallet and commit the task receipt together.                                                                                                                                                                  |

Credit quantity is the Price's units multiplied by the line quantity. For example, 137 single units grant 137 credits at a 100% discount, and two checkout units grant 2,000. The paid amount determines refund value. Optional `creditsExpiresAt` sets the expiry, with no expiry when omitted. `planExpiresAt` is required on a new plan invoice. Active gift plans, including Pro, cannot be upgraded or renewed by another gift. A user may purchase a subscription while holding a gift.

A bundle uses separate plan and member-credit invoices with the same expiry. Store both Stripe IDs and retry each original invoice independently. If a purchase wins the race with the grant, the purchased subscription retains its ID, tier and renewal. The independent paid member-credit invoice still settles. Replaying a previously declined plan after cancellation cannot activate it.

## Task offers

The task instance comprises the workspace, optional member, `taskKey` and optional `taskInstance`. App supports `connector`, `slack`, `imessage`, `workflow`, `invite` and `checkin`. An advance offer keeps the same `taskInstance` from draft to payment. At settlement the issuer sets `taskCompletionKey` to the original financial key for that completion, including the same key used by any earlier issuer. App accepts the completion once across both forms. An optional UUID in `taskSourceEventId` correlates the receipt with a product event. Issuers can keep a separate operation identifier for their own recovery.

| Stripe event                                                        | App behavior                                                                                                                                                                                                                                       |
| ------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `invoice.created`, `invoice.updated`                                | Re-read the draft from Stripe and display its zero-total credit offer. Stripe can create the draft before the line is attached. The latest draft for an instance supersedes earlier drafts. Removing its valid line removes the advertised amount. |
| `invoice.finalized`                                                 | An open offer still awaits settlement.                                                                                                                                                                                                             |
| `invoice.deleted`, `invoice.voided`, `invoice.marked_uncollectible` | Withdraw that invoice. Keep its tombstone so delayed events cannot revive it.                                                                                                                                                                      |
| `invoice.paid`                                                      | The paid reward is terminal for the instance, including a payment observed before the draft. Replay of either the invoice or the same task instance cannot pay twice.                                                                              |

Product events count task completions. Earned amounts come from committed wallet receipts. Existing priced drafts remain promises: show their original amount until settlement or withdrawal. An active offer by itself neither completes a task nor puts it into review.

`OKOU_REWARD_CATALOG_PRODUCT_ID` selects a versioned Stripe Product for prospective task amounts. The API reads and caches its metadata; it never asks Marketing to render the task menu. The Product uses `okou_reward_catalog=1`, `catalog_version`, `validity_days`, and positive integer metadata values named `<task>_credits` for connector, Slack, iMessage, workflow, invitation and check-in. The exact keys are `connector_credits`, `slack_credits`, `imessage_credits`, `workflow_credits`, `invite_credits`, and `checkin_credits`. Publish a separate Product ID for every revision; do not mutate a published catalog in place. The Product describes reward terms and is not an invoice line. The existing single-credit Price and integer quantity remain the financial grant authority.

When configured, the catalog supplies display amounts without a per-user draft, including daily check-in. An existing active draft takes precedence so accepted promises keep their amount. A withdrawn old draft no longer masks the catalog for a future opportunity. Invalid or unreadable configured catalogs return 503 rather than fabricating an amount. Deployments without a catalog retain the historical amount fallback. With no active original offer, a withdrawn or paid invoice does not suppress the prospective catalog or fallback amount. Task limits and committed completion/payment counts continue to determine whether the user can earn another reward.

## Deployment and compatibility

API deployments read the grant Price IDs and `OKOU_REWARD_CATALOG_PRODUCT_ID` from GitHub Actions variables. Set live Price IDs in the `production` environment. An unconfigured grant Price grants no entitlement.

1. Apply the App database migration and deploy the App receiver and status readers. Register the environment-specific Prices and subscribe the App webhook endpoint to the invoice events above. Keep the historical grant Price and the ordinary subscription events enabled.
2. Deploy the issuer with its original reader available. Configure dedicated grant Prices and the credit discount restricted to the intended product. A grant invoice must have a zero total and zero amount due before finalization and payment. Enable new issuance only after App recognizes those Prices. A persisted operation keeps its chosen format across retries and flag changes.
3. Keep existing subscription IDs, coupon/code quotas and credit lots. Continue pending redemptions in their stored format, including legacy bundled invoices. Existing accepted plans expire on their recorded end dates. The App migration seeds receipts from standalone wallet invoices and member bonus lots. It also preserves standalone entitlement invoice references so a replay can match the original workspace, source and field after a later plan change. Historical task aliases prevent the same task settling once through each format.
4. Remove the historical readers after old producers and unacknowledged invoice IDs are reconciled. Historical settlement and progress callback queues have their own acknowledgements. Compare both before removing a callback. Catalog-backed rewards create invoices only after task completion. Activate the same immutable catalog Product in App, Atom and Marketing after their readers are deployed. Keep historical callbacks and previously bound invoices until their own work is reconciled; catalog activation does not authorize deleting financial audit records.

## Contract fixtures

The App contract check reads these examples. Event tests additionally exercise signed webhook delivery, wallet writes, subscription protection, historical formats and reordered deliveries.

```json invoice-contract-fixtures
{
  "catalog": {
    "OKOU_PRICE_PLAN_GRANT_PRO": { "kind": "plan", "tier": "pro" },
    "OKOU_PRICE_PLAN_GRANT_TEAM": { "kind": "plan", "tier": "team" },
    "OKOU_PRICE_CREDIT_SINGLE": { "kind": "credits", "units": 1 },
    "OKOU_PRICE_CUSTOM_CREDIT_UNIT": { "kind": "credits", "units": 1000 }
  },
  "metadata": [
    "orgId",
    "userId",
    "type",
    "planExpiresAt",
    "creditsExpiresAt",
    "taskKey",
    "taskInstance",
    "taskCompletionKey",
    "taskSourceEventId"
  ],
  "examples": [
    {
      "name": "one-month Pro",
      "priceRole": "OKOU_PRICE_PLAN_GRANT_PRO",
      "quantity": 1,
      "metadata": {
        "orgId": "org_contract",
        "planExpiresAt": "2099-02-01T00:00:00Z"
      },
      "expected": { "kind": "plan", "tier": "pro" }
    },
    {
      "name": "finite Team",
      "priceRole": "OKOU_PRICE_PLAN_GRANT_TEAM",
      "quantity": 1,
      "metadata": {
        "orgId": "org_contract",
        "planExpiresAt": "2099-02-01T00:00:00Z"
      },
      "expected": { "kind": "plan", "tier": "team" }
    },
    {
      "name": "discounted member task",
      "priceRole": "OKOU_PRICE_CREDIT_SINGLE",
      "quantity": 137,
      "metadata": {
        "type": "credit_purchase",
        "orgId": "org_contract",
        "userId": "user_contract",
        "taskKey": "connector",
        "taskInstance": "next-connector-offer",
        "taskCompletionKey": "connector:user_contract:builtin:example"
      },
      "expected": { "kind": "usagePackCredits", "credits": 137 }
    },
    {
      "name": "workspace purchase",
      "priceRole": "OKOU_PRICE_CUSTOM_CREDIT_UNIT",
      "quantity": 2,
      "metadata": { "type": "credit_purchase", "orgId": "org_contract" },
      "expected": { "kind": "credits", "credits": 2000 }
    },
    {
      "name": "plan without expiry",
      "priceRole": "OKOU_PRICE_PLAN_GRANT_PRO",
      "quantity": 1,
      "metadata": { "orgId": "org_contract" },
      "expected": null
    },
    {
      "name": "missing task key",
      "priceRole": "OKOU_PRICE_CREDIT_SINGLE",
      "quantity": 100,
      "metadata": {
        "type": "credit_purchase",
        "orgId": "org_contract",
        "taskInstance": "orphan"
      },
      "expected": null
    },
    {
      "name": "completion without its original offer instance",
      "priceRole": "OKOU_PRICE_CREDIT_SINGLE",
      "quantity": 100,
      "metadata": {
        "type": "credit_purchase",
        "orgId": "org_contract",
        "taskKey": "connector",
        "taskCompletionKey": "unbound"
      },
      "expected": null
    }
  ]
}
```

## Historical plan invoice fixtures

These examples preserve the wire fields of a seven-day grant and a redemption that included 20,000 member credits. The Price ID is the historical Price configured in the App test environment. The compatibility tests supply the workspace's customer and replace the sample recipient and tier. They send the original metadata fields and line period through the billing webhook and verify the stored subscription status through the billing API.

```json historical-plan-invoice-fixtures
{
  "subscriptionStatus": "atom_grant",
  "line": {
    "price": { "id": "price_bdd_atom_grant" },
    "quantity": 1,
    "period": { "start": 1780315200, "end": 1780920000 }
  },
  "planMetadata": {
    "purpose": "atom_grant",
    "orgId": "org_contract",
    "tier": "pro",
    "duration": "7d",
    "atomGrantExpiresAt": "2026-06-08T12:00:00.000Z"
  },
  "bundledMetadata": {
    "purpose": "atom_grant",
    "source": "atom_redeem_code",
    "planVersion": "usagePack",
    "orgId": "org_contract",
    "userId": "user_contract",
    "tier": "team",
    "duration": "7d",
    "atomGrantExpiresAt": "2026-06-08T12:00:00.000Z",
    "creditsAmount": "20000",
    "creditsExpiresAt": "2026-06-08T12:00:00.000Z"
  }
}
```
