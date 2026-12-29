import { FileChartColumn, GalleryHorizontalEnd } from "lucide-react";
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

interface PresentationOptionsProps {
  readonly signals: ComposerSignals;
  readonly inMenu: boolean;
}

function triggerClass(inMenu: boolean) {
  return inMenu
    ? "h-auto min-h-11 min-w-0 gap-3 border-transparent bg-transparent px-2 hover:bg-state-hover disabled:hover:bg-transparent"
    : "h-8 w-auto min-w-8 gap-1.5 border-transparent bg-transparent px-2 text-xs text-muted-foreground hover:bg-state-hover disabled:hover:bg-transparent";
}

export function ComposerPresentationOptions({
  signals,
  inMenu,
}: PresentationOptionsProps) {
  const mode = useGet(signals.create.mode$);
  if (mode !== "presentation") {
    return null;
  }

  return (
    <>
      <PresentationFormatSelect signals={signals} inMenu={inMenu} />
      <PresentationSlideCountSelect signals={signals} inMenu={inMenu} />
    </>
  );
}

function PresentationFormatSelect({
  signals,
  inMenu,
}: PresentationOptionsProps) {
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
  const label = t(($) => {
    return $.chat.taskChips.visualization.outputFormat;
  });
  const selectTrigger = (
    <SelectTrigger
      compactIcon={!inMenu}
      disabled={lockedToHtml}
      aria-label={label}
      aria-description={lockedToHtml ? htmlOnlyHint : undefined}
      className={triggerClass(inMenu)}
    >
      {inMenu && (
        <>
          <FileChartColumn
            aria-hidden
            className="size-4 shrink-0 text-muted-foreground"
          />
          <span className="shrink-0">{label}</span>
        </>
      )}
      <SelectValue
        className={inMenu ? "text-right text-muted-foreground" : undefined}
      />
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
        render={
          <span className={inMenu ? "flex" : "inline-flex"}>
            {selectTrigger}
          </span>
        }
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
  inMenu,
}: PresentationOptionsProps) {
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

  const label = t(($) => {
    return $.chat.composer.create.slideCount;
  });
  return (
    <Select
      items={items}
      value={slideCount}
      onValueChange={(value) => {
        detach(selectSlideCount(value, viewSignal), Reason.DomCallback);
      }}
    >
      <SelectTrigger
        compactIcon={!inMenu}
        aria-label={label}
        className={triggerClass(inMenu)}
      >
        {inMenu && (
          <>
            <GalleryHorizontalEnd
              aria-hidden
              className="size-4 shrink-0 text-muted-foreground"
            />
            <span className="shrink-0">{label}</span>
          </>
        )}
        <SelectValue
          className={inMenu ? "text-right text-muted-foreground" : undefined}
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
