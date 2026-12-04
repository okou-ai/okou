import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { isFreeBillingPlan$ } from "../../signals/okou-page/billing.ts";
import {
  PRESENTATION_SLIDE_COUNTS,
  presentationSlideCountRequiresPaidPlan,
} from "../../signals/okou-page/composer-create.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ProBadge } from "./components/model-provider-picker.tsx";

export function ComposerPresentationOptions({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const mode = useGet(signals.create.mode$);
  if (mode !== "presentation") {
    return null;
  }

  return <PresentationSlideCountSelect signals={signals} />;
}

function PresentationSlideCountSelect({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const slideCount = useGet(signals.create.presentationSlideCount$);
  const selectSlideCount = useSet(signals.create.selectPresentationSlideCount$);
  const pageSignal = useGet(pageSignal$);

  const freePlan = useLoadable(isFreeBillingPlan$);
  const isFreePlan = freePlan.state === "hasData" && freePlan.data;

  const items = PRESENTATION_SLIDE_COUNTS.map((value) => {
    return {
      value,
      label:
        value === "auto"
          ? t(($) => {
              return $.chat.composer.create.slideCountAuto;
            })
          : t(
              ($) => {
                return $.chat.composer.create.slideCountRange;
              },
              {
                range: value.replace("-", "–"),
              },
            ),
    };
  });

  return (
    <Select
      items={items}
      value={slideCount}
      onValueChange={(value) => {
        detach(selectSlideCount(value, pageSignal), Reason.DomCallback);
      }}
    >
      <SelectTrigger
        aria-label={t(($) => {
          return $.chat.composer.create.slideCount;
        })}
        className="h-8 w-auto shrink-0 gap-1 border-transparent bg-transparent px-2 text-xs text-muted-foreground hover:bg-state-hover [&>[data-slot=select-icon]>svg]:size-3"
      >
        <SelectValue
          placeholder={t(
            ($) => {
              return $.chat.composer.create.slideCountRange;
            },
            { range: "8" },
          )}
        />
      </SelectTrigger>
      <SelectContent side="top" align="start">
        {items.map((item) => {
          return (
            <SelectItem
              key={item.value}
              value={item.value}
              label={item.label}
              className="[&>:first-child]:w-full"
            >
              <span className="flex items-center justify-between gap-2">
                {item.label}
                {isFreePlan &&
                  presentationSlideCountRequiresPaidPlan(item.value) && (
                    <ProBadge />
                  )}
              </span>
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}
