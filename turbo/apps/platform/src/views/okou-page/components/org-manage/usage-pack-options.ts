import type { MemberUsagePackOption } from "../../../../signals/okou-page/settings/usage-pack-pricing-state.ts";

import { i18n } from "../../../../i18n/index.ts";

/** Number and whole-dollar formatters for usage-pack copy. */
export interface UsagePackFormats {
  readonly number: Intl.NumberFormat;
  readonly usdWhole: Intl.NumberFormat;
}

export function usagePackOptionLabel(
  item: MemberUsagePackOption,
  formats: UsagePackFormats,
): string {
  if (item.usagePackUsd === 0) {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.noPackage;
    });
  }
  const discount = Math.round((item.bonusCredits / item.totalCredits) * 100);
  return i18n.t(
    ($) => {
      return $.billing.plans.usagePacks.packOption;
    },
    {
      credits: formats.number.format(item.totalCredits),
      discount,
      price: formats.usdWhole.format(item.priceUsd),
    },
  );
}

export function parseUsagePackOption<T extends number>(
  value: string,
  catalog: readonly { readonly usagePackUsd: T }[],
): T {
  const item = catalog.find((candidate) => {
    return String(candidate.usagePackUsd) === value;
  });
  if (!item) {
    throw new Error(`Unknown member usage selection: ${value}`);
  }
  return item.usagePackUsd;
}
