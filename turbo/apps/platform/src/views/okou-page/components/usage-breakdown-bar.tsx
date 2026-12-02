import type {
  UsageRecordKind,
  UsageRecordKindBreakdown,
} from "@okouai/api-contracts/contracts/usage-record";
import { useGet, useLastResolved } from "ccstate-react";
import {
  Tooltip,
  TooltipContent,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";

import { i18n } from "../../../i18n/index.ts";
import { buildCreditUsageDisplaySegments } from "../../../lib/credit-usage-display.ts";
import { modelCatalog$ } from "../../../signals/external/model-catalog.ts";
import { numberFormat$ } from "../../../signals/locale-formatters.ts";

export const USAGE_KIND_META = {
  model: {
    color: "bg-usage-kind-model",
  },
  image: {
    color: "bg-usage-kind-image",
  },
  video: {
    color: "bg-usage-kind-video",
  },
  connector: {
    color: "bg-usage-kind-connector",
  },
  other: {
    color: "bg-usage-kind-other",
  },
} as const satisfies Record<UsageRecordKind, { color: string }>;

export function usageKindLabel(kind: UsageRecordKind): string {
  switch (kind) {
    case "model": {
      return i18n.t(($) => {
        return $.usage.kinds.model;
      });
    }
    case "image": {
      return i18n.t(($) => {
        return $.usage.kinds.image;
      });
    }
    case "video": {
      return i18n.t(($) => {
        return $.usage.kinds.video;
      });
    }
    case "connector": {
      return i18n.t(($) => {
        return $.usage.kinds.connector;
      });
    }
    case "other": {
      return i18n.t(($) => {
        return $.usage.kinds.other;
      });
    }
  }
}

export function UsageBreakdownBar({
  credits,
  breakdown,
  max,
  testIdPrefix = "usage-kind-segment",
}: {
  credits: number;
  breakdown: readonly UsageRecordKindBreakdown[];
  max: number;
  testIdPrefix?: string;
}) {
  const catalog = useLastResolved(modelCatalog$);
  const numberFormat = useGet(numberFormat$);
  const segments = buildCreditUsageDisplaySegments(breakdown, catalog);
  if (credits <= 0 || segments.length === 0) {
    return null;
  }

  // The outer track compares magnitude across sibling rows. The segments inside
  // the fill show this row's usage mix.
  return (
    <div className="mt-2.5 h-1.5 w-full overflow-hidden rounded-full bg-foreground/8">
      <div
        className="flex h-full overflow-hidden rounded-full"
        style={{ width: `${(credits / max) * 100}%` }}
      >
        {segments.map((segment) => {
          const meta = USAGE_KIND_META[segment.kind];
          const width = `${(segment.credits / credits) * 100}%`;
          return (
            <Tooltip key={segment.kind}>
              <TooltipTrigger
                render={
                  <div
                    className={`${meta.color} h-full cursor-default first:rounded-l-full last:rounded-r-full transition-shadow hover:z-10 hover:ring-2 hover:ring-foreground/30`}
                    style={{ width }}
                    data-testid={`${testIdPrefix}-${segment.kind}`}
                  />
                }
              />
              <TooltipContent
                side="top"
                sideOffset={8}
                className="max-w-64 border shadow-md bg-popover! text-popover-foreground!"
              >
                <div className="font-medium text-foreground">
                  {usageKindLabel(segment.kind)} -{" "}
                  {numberFormat.format(segment.credits)}
                </div>
                <div className="mt-1 flex flex-col gap-0.5">
                  {segment.rows.map((row) => {
                    return (
                      <div
                        key={row.key}
                        className="flex min-w-0 justify-between gap-3 text-xs text-muted-foreground"
                      >
                        <span className="truncate">{row.label}</span>
                        <span className="shrink-0 tabular-nums">
                          {numberFormat.format(row.credits)}
                        </span>
                      </div>
                    );
                  })}
                </div>
              </TooltipContent>
            </Tooltip>
          );
        })}
      </div>
    </div>
  );
}
