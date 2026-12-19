import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import { PRESENTATION_OUTPUT_FORMATS } from "@okouai/core/presentation-output-format";
import { updatePresentationFormat$ } from "../../signals/okou-page/settings/presentation-format-preference.ts";
import { presentationFormatPreference$ } from "../../signals/okou-page/presentation-output-format.ts";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { isFreeBillingPlan$ } from "../../signals/okou-page/billing.ts";
import {
  PRESENTATION_SLIDE_COUNTS,
  presentationSlideCountRequiresPaidPlan,
} from "../../signals/okou-page/composer-create.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ProBadge } from "./components/model-provider-picker.tsx";

const TRIGGER_CLASS =
  "h-8 w-auto shrink-0 gap-1 border-transparent bg-transparent px-2 text-xs text-muted-foreground hover:bg-state-hover [&>[data-slot=select-icon]>svg]:size-3";

export function ComposerPresentationOptions({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const mode = useGet(signals.create.mode$);
  if (mode !== "presentation") {
    return null;
  }

  return (
    <>
      <PresentationFormatSelect signals={signals} />
      <PresentationSlideCountSelect signals={signals} />
    </>
  );
}

function PresentationFormatSelect({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const preference = useLoadable(presentationFormatPreference$);
  const selected = useGet(signals.create.presentationFormat$);
  const setSelected = useSet(signals.create.presentationFormat$);
  const select = useSet(updatePresentationFormat$);
  const rootSignal = useGet(rootSignal$);

  const items = PRESENTATION_OUTPUT_FORMATS.map((value) => {
    return {
      value,
      label:
        value === "html"
          ? t(($) => {
              return $.chat.composer.presentationFormat.html;
            })
          : t(($) => {
              return $.chat.composer.presentationFormat.pptx;
            }),
    };
  });
  return (
    <Select
      items={items}
      value={
        selected ??
        (preference.state === "hasData" ? preference.data : null) ??
        "html"
      }
      onValueChange={(format) => {
        if (format !== null) {
          setSelected(format);
          // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
          detach(select(format, rootSignal), Reason.DomCallback);
        }
      }}
    >
      <SelectTrigger
        aria-label={t(($) => {
          return $.chat.taskChips.visualization.outputFormat;
        })}
        className={TRIGGER_CLASS}
      >
        <SelectValue />
      </SelectTrigger>
      <SelectContent
        side="top"
        align="start"
        className="w-72 max-w-[calc(100vw-2rem)]"
      >
        {items.map(({ value, label }) => {
          const description =
            value === "html"
              ? t(($) => {
                  return $.chat.composer.presentationFormat.htmlDescription;
                })
              : t(($) => {
                  return $.chat.composer.presentationFormat.pptxDescription;
                });
          return (
            <SelectItem
              key={value}
              value={value}
              label={label}
              aria-label={label}
              aria-description={description}
            >
              <span className="block">{label}</span>
              <span className="block text-xs text-muted-foreground">
                {description}
              </span>
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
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
        className={TRIGGER_CLASS}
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
