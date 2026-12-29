import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { Button } from "@okouai/ui";
import { ArrowUpRight } from "lucide-react";
import type { ComposerWebsitePreview } from "../../signals/okou-page/chat-composer.ts";
import {
  WEBSITE_PREVIEW_PLACEHOLDER_SIZE,
  websitePreview,
} from "./composer-template-catalog.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";

function websitePreviewConfirmation(item: ComposerWebsitePreview) {
  if ("referencePrompt" in item) {
    return {
      kind: "example" as const,
      selection: null,
      prompt: item.referencePrompt,
      fromPage: item.fromPage === true,
    };
  }
  const selection = websitePreview(item);
  if (item.examplePrompt === undefined) {
    return { kind: "template" as const, selection };
  }
  return {
    kind: "example" as const,
    selection,
    prompt: item.examplePrompt,
    fromPage: item.fromPage === true,
  };
}

function WebsiteTemplatePreviewDialog({
  item,
  open,
  onOpenChange,
  onOpenChangeComplete,
  signals,
}: {
  item: ComposerWebsitePreview;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onOpenChangeComplete: (open: boolean) => void;
  signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const finalFocus = useSet(signals.template.templatePreviewFinalFocus$);
  const previewLoaded = useGet(signals.template.websiteTemplatePreviewLoaded$);
  const markPreviewLoaded = useSet(
    signals.template.markWebsiteTemplatePreviewLoaded$,
  );
  const confirmPreview = useSet(
    signals.template.confirmWebsiteTemplatePreview$,
  );
  const lifetime = useViewSignal();
  const isReference = "referencePrompt" in item;
  const { examplePrompt } = item;
  const placeholderUrl = r2ImageTransformUrl(
    item.previewImageUrl,
    WEBSITE_PREVIEW_PLACEHOLDER_SIZE,
  );

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      onOpenChangeComplete={onOpenChangeComplete}
    >
      <DialogContent
        finalFocus={finalFocus}
        aria-describedby={undefined}
        closeLabel={t(($) => {
          return $.artifacts.actions.close;
        })}
        maxWidth="6xl"
        height={760}
        contentClassName="flex flex-col gap-0 overflow-hidden p-0"
      >
        <DialogHeader className="h-[68px] shrink-0 justify-center px-6 pr-14 text-left">
          <DialogTitle className="flex min-w-0 max-w-full items-center justify-start gap-1.5 text-left text-base leading-none">
            <span className="shrink-0 text-muted-foreground">
              {t(($) => {
                return $.artifacts.templates.website;
              })}
            </span>
            <span className="shrink-0 text-muted-foreground">/</span>
            <span className="block min-w-0 truncate leading-none">
              {item.title}
            </span>
          </DialogTitle>
        </DialogHeader>
        <div className="min-h-0 flex-1 px-6 pb-6 pt-0.5">
          <div className="relative h-full overflow-hidden rounded-xl border border-border bg-background">
            <img
              src={placeholderUrl}
              alt=""
              aria-hidden="true"
              className={`pointer-events-none absolute inset-0 z-10 h-full w-full bg-background object-contain object-top ${
                previewLoaded ? "hidden" : "block"
              }`}
            />
            <iframe
              title={t(
                ($) => {
                  return $.artifacts.templates.fullPreview;
                },
                {
                  title: item.title,
                },
              )}
              src={item.previewUrl}
              referrerPolicy={isReference ? "no-referrer" : undefined}
              sandbox={
                isReference
                  ? "allow-same-origin allow-scripts allow-downloads"
                  : "allow-same-origin allow-scripts"
              }
              allow={isReference ? item.iframeAllow : undefined}
              className="h-full w-full border-0 bg-background"
              onLoad={markPreviewLoaded}
            />
          </div>
        </div>
        {(item.fromPage || examplePrompt !== undefined) && (
          <div className="flex shrink-0 items-center justify-end gap-3 px-6 pb-4">
            {examplePrompt !== undefined && (
              <p className="mr-auto min-w-0 text-sm text-muted-foreground">
                {examplePrompt}
              </p>
            )}
            <Button
              type="button"
              size="sm"
              className="shrink-0"
              onClick={() => {
                detach(
                  confirmPreview(websitePreviewConfirmation(item), lifetime),
                  Reason.DomCallback,
                );
              }}
            >
              {examplePrompt === undefined
                ? t(($) => {
                    return $.artifacts.templates.useThisTemplate;
                  })
                : t(($) => {
                    return $.chat.websiteExamples.use;
                  })}
              {examplePrompt !== undefined && (
                <ArrowUpRight size={14} aria-hidden />
              )}
            </Button>
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}

export function WebsiteTemplatePreviewDialogSlot({
  signals,
}: {
  signals: ComposerSignals;
}) {
  const item = useGet(signals.template.websiteTemplatePreviewItem$);
  const open = useGet(signals.template.templatePreviewOpen$);
  const closePreview = useSet(signals.template.closeTemplatePreview$);
  const completeClose = useSet(signals.template.completeTemplatePreviewClose$);

  if (item === null) {
    return null;
  }

  return (
    <WebsiteTemplatePreviewDialog
      item={item}
      open={open}
      signals={signals}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          closePreview();
        }
      }}
      onOpenChangeComplete={(nextOpen) => {
        if (!nextOpen) {
          completeClose();
        }
      }}
    />
  );
}
