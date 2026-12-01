import type { FeedItem } from "@okouai/api-contracts/contracts/feed";

// Older API builds select all active `event` rows and decode each as a paused
// automation. Keep expiring reminders distinguishable in storage during rollback.
export type FeedItemType = FeedItem["type"] | "purchased-credit-expiry";
export type FeedItemContent = NonNullable<FeedItem["content"]>;
export type FeedItemState = FeedItem["state"];
