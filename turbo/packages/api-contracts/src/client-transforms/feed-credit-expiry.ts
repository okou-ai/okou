import {
  feedContract,
  isPurchasedCreditExpiryEvent,
  type PurchasedCreditExpiryEvent,
} from "../contracts/feed";
import {
  feedListArtifactTransforms,
  feedSummaryArtifactTransforms,
} from "./artifact-mentions";
import type { ClientResponseTransform } from "./types";

const { list, summary } = feedContract;

// Installed iOS readers and the submitted build expect separate billing fields.
// Retire these two projections when the iOS floors and submission allow inline
// events (#60107). Artifact projection remains independent of this rollout.
export const feedListIosTransforms: readonly ClientResponseTransform[] = [
  ...feedListArtifactTransforms,
  {
    client: "ios",
    method: list.method,
    path: list.path,
    status: 200,
    maxVersion: null,
    since: "#60110",
    transform(body) {
      const page = list.responses[200].parse(body);
      const creditExpiryReminders: {
        position: number;
        item: PurchasedCreditExpiryEvent;
      }[] = [];
      const items = page.items.filter((item, position) => {
        if (!isPurchasedCreditExpiryEvent(item)) return true;
        creditExpiryReminders.push({ position, item });
        return false;
      });
      return creditExpiryReminders.length
        ? { ...page, items, creditExpiryReminders }
        : page;
    },
  },
];

export const feedSummaryIosTransforms: readonly ClientResponseTransform[] = [
  ...feedSummaryArtifactTransforms,
  {
    client: "ios",
    method: summary.method,
    path: summary.path,
    status: 200,
    maxVersion: null,
    since: "#60110",
    transform(body) {
      const result = summary.responses[200].parse(body);
      const first = result.firstItem;
      return first && isPurchasedCreditExpiryEvent(first)
        ? { ...result, firstItem: null, firstCreditExpiryReminder: first }
        : result;
    },
  },
];
