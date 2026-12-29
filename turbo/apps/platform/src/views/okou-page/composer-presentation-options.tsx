import { FileChartColumn, GalleryHorizontalEnd, Monitor } from "lucide-react";
import { cn } from "@okouai/ui/lib/utils";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import { TooltipHint } from "@okouai/ui/components/ui/tooltip";
import { PRESENTATION_OUTPUT_FORMATS } from "@okouai/core/presentation-output-format";
import { presentationFormatPreference$ } from "../../signals/okou-page/presentation-output-format.ts";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { isFreeBillingPlan$ } from "../../signals/okou-page/billing.ts";
import {
  PRESENTATION_SLIDE_COUNTS,
  presentationSlideCountRequiresPaidPlan,
} from "../../signals/okou-page/composer-create.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ProBadge } from "./components/model-provider-picker.tsx";

const TRIGGER_CLASS =
  "h-8 w-auto min-w-6 justify-center gap-1 rounded-none border-transparent border-l-control-border bg-transparent px-1.5 text-xs text-muted-foreground hover:bg-state-hover disabled:hover:bg-transparent @max-[12.5rem]/task:px-1 @max-[22rem]/task:[&>[data-slot=select-icon]]:hidden task-wide:rounded-lg task-wide:border-l-transparent task-wide:px-2 [&>[data-slot=select-icon]>svg]:size-3";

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
  const lockedToHtmlLoadable = useLastLoadable(
    signals.create.presentationFormatLockedToHtml$,
  );
  const selected = useGet(signals.create.presentationFormat$);
  const selectFormat = useSet(signals.create.selectPresentationFormat$);
  const rootSignal = useGet(rootSignal$);

  const lockedToHtml =
    lockedToHtmlLoadable.state === "hasData" && lockedToHtmlLoadable.data;
  const htmlOnlyHint = t(($) => {
    return $.chat.composer.presentationFormat.htmlOnlyHint;
  });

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
  const format = lockedToHtml
    ? "html"
    : (selected ??
      (preference.state === "hasData" ? preference.data : null) ??
      "html");
  const FormatIcon = format === "html" ? Monitor : FileChartColumn;
  const selectTrigger = (
    <SelectTrigger
      disabled={lockedToHtml}
      aria-label={t(($) => {
        return $.chat.taskChips.visualization.outputFormat;
      })}
      aria-description={lockedToHtml ? htmlOnlyHint : undefined}
      className={TRIGGER_CLASS}
    >
      <SelectValue className="@max-[9.5rem]/task:sr-only" />
      <FormatIcon
        aria-hidden
        className="size-4 shrink-0 @min-[7rem]/task:hidden"
      />
      <span
        aria-hidden
        className="hidden truncate @min-[7rem]/task:@max-[9.5rem]/task:block"
      >
        {format.toUpperCase()}
      </span>
    </SelectTrigger>
  );
  return (
    <Select
      disabled={lockedToHtml}
      items={items}
      value={format}
      onValueChange={(nextFormat) => {
        if (!lockedToHtml && nextFormat !== null) {
          detach(selectFormat(nextFormat, rootSignal), Reason.DomCallback);
        }
      }}
    >
      <TooltipHint
        disabled={!lockedToHtml}
        delay={200}
        side="top"
        render={<span className="inline-flex min-w-0">{selectTrigger}</span>}
      >
        <p className="text-xs">{htmlOnlyHint}</p>
      </TooltipHint>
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
  const viewSignal = useViewSignal();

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

  const compactCount = slideCount === null ? "8" : slideCount.replace("-", "–");
  return (
    <Select
      items={items}
      value={slideCount}
      onValueChange={(value) => {
        detach(selectSlideCount(value, viewSignal), Reason.DomCallback);
      }}
    >
      <SelectTrigger
        aria-label={t(($) => {
          return $.chat.composer.create.slideCount;
        })}
        className={cn(TRIGGER_CLASS, "rounded-r-lg")}
      >
        <SelectValue
          className={
            slideCount === "auto"
              ? "@max-[7rem]/task:sr-only"
              : slideCount
                ? "@max-[12rem]/task:sr-only"
                : "@max-[10rem]/task:sr-only"
          }
          placeholder={t(
            ($) => {
              return $.chat.composer.create.slideCountRange;
            },
            { range: "8" },
          )}
        />
        {slideCount && (
          <GalleryHorizontalEnd
            aria-hidden
            className="size-4 shrink-0 @min-[7rem]/task:hidden"
          />
        )}
        {slideCount !== "auto" && (
          <span
            aria-hidden
            className={cn(
              "hidden truncate",
              slideCount
                ? "@min-[7rem]/task:@max-[12rem]/task:block"
                : "@max-[10rem]/task:block",
            )}
          >
            {compactCount}
          </span>
        )}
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
