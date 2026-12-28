import { Button, buttonVariants, cn, TooltipHint } from "@okouai/ui";
import { useResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { Root } from "hast";
import { Download, FileType2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  generateMessagePdf$,
  GenerateMessagePdfEvent,
  idlePdfFilename$,
  messagePdfActionRef$,
} from "../../signals/chat-page/chat-message-pdf.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

export function MessagePdfAction({
  threadId,
  eventIds,
  contents,
  trees,
}: {
  readonly threadId: string;
  readonly eventIds: readonly string[];
  readonly contents: readonly string[];
  readonly trees: readonly Root[];
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const actionRef = useSet(messagePdfActionRef$);
  const [operation, generate] = useLoadableSet(generateMessagePdf$);
  const filename = useResolved(
    operation.state === "hasData" ? operation.data.filename$ : idlePdfFilename$,
  );
  const generating = operation.state === "loading";
  const label =
    operation.state === "hasData"
      ? t(($) => {
          return $.chat.actions.downloadPdf;
        })
      : generating
        ? t(($) => {
            return $.chat.actions.generatingPdf;
          })
        : t(($) => {
            return $.chat.actions.generatePdf;
          });

  return (
    <span
      ref={actionRef}
      data-message-pdf-action
      className="inline-flex items-center gap-1"
    >
      <TooltipHint
        delay={300}
        side="bottom"
        render={
          operation.state === "hasData" ? (
            <a
              ref={operation.data.ref}
              download={filename ?? "okou-message.pdf"}
              aria-label={label}
              className={cn(
                buttonVariants({
                  variant: "quiet",
                  size: "icon-xs",
                  iconSize: "sm",
                }),
                "text-muted-foreground/60",
              )}
            >
              <Download aria-hidden />
            </a>
          ) : (
            <Button
              type="button"
              variant="quiet"
              size="icon-xs"
              iconSize="sm"
              pending={generating}
              className="text-muted-foreground/60"
              aria-label={label}
              onClick={(event) => {
                const trigger = event.currentTarget;
                trigger.dispatchEvent(
                  new GenerateMessagePdfEvent((ownerSignal) => {
                    detach(
                      generate(
                        { threadId, eventIds, contents, trees, trigger },
                        AbortSignal.any([viewSignal, ownerSignal]),
                      ),
                      Reason.DomCallback,
                      "generate message PDF",
                    );
                  }),
                );
              }}
            >
              <FileType2 aria-hidden />
            </Button>
          )
        }
      >
        {label}
      </TooltipHint>
      {operation.state === "hasError" ? (
        <span role="alert" className="text-xs text-destructive">
          {t(($) => {
            return $.chat.actions.pdfGenerationFailed;
          })}
        </span>
      ) : null}
    </span>
  );
}
