import { Button, FullscreenPanel } from "@okouai/ui";
import { useGet, useLoadable, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Loader2, Maximize, Minimize, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { WhiteboardSignals } from "../../signals/okou-page/whiteboard.ts";
import {
  retryWhiteboardEditor$,
  whiteboardEditor$,
  whiteboardPanelRef$,
} from "../../signals/okou-page/whiteboard-editor.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { theme$ } from "../../signals/theme.ts";
import { detach, Reason } from "../../signals/utils.ts";

function WhiteboardCanvas({
  signals,
}: {
  readonly signals: WhiteboardSignals;
}) {
  const { t } = useTranslation();
  const runtime = useLoadable(whiteboardEditor$);
  const scene = useLastLoadable(signals.scene$);
  const change = useSet(signals.change$);
  const registerExporter = useSet(signals.registerExporter$);
  const retry = useSet(retryWhiteboardEditor$);
  const open = useSet(signals.open$);
  const signal = useGet(pageSignal$);
  const theme = useGet(theme$);
  if (runtime.state === "hasError" || scene.state === "hasError") {
    return (
      <div
        role="alert"
        className="flex flex-1 flex-col items-center justify-center gap-3 p-6 text-sm"
      >
        <p>
          {t(($) => {
            return $.chat.whiteboard.loadFailed;
          })}
        </p>
        <Button
          type="button"
          variant="outline"
          size="sm"
          onClick={() => {
            retry();
            detach(open(signal), Reason.DomCallback, "reload local whiteboard");
          }}
        >
          {t(($) => {
            return $.chat.whiteboard.retry;
          })}
        </Button>
      </div>
    );
  }
  if (runtime.state !== "hasData" || scene.state !== "hasData") {
    return (
      <div
        role="status"
        className="flex flex-1 items-center justify-center gap-2 text-sm text-muted-foreground"
      >
        <Loader2 className="size-4 animate-spin" aria-hidden="true" />
        {t(($) => {
          return $.chat.whiteboard.loading;
        })}
      </div>
    );
  }
  const Editor = runtime.data.default;
  return (
    <div className="min-h-0 flex-1">
      <Editor
        initialScene={scene.data}
        onReady={registerExporter}
        onChange={(next) => {
          detach(
            change(next, signal),
            Reason.DomCallback,
            "save local whiteboard",
          );
        }}
        theme={theme}
      />
    </div>
  );
}

export function WhiteboardPanel({
  signals,
}: {
  readonly signals: WhiteboardSignals;
}) {
  const { t } = useTranslation();
  const fullscreen = useGet(signals.fullscreen$);
  const hasContent = useGet(signals.hasContent$);
  const submitted = useGet(signals.submitted$);
  const toggleFullscreen = useSet(signals.toggleFullscreen$);
  const close = useSet(signals.close$);
  const [submission, submit] = useLoadableSet(signals.submit$);
  const panelRef = useSet(whiteboardPanelRef$);
  const signal = useGet(pageSignal$);
  const submitting = submission.state === "loading";
  const closeLabel = submitted
    ? t(($) => {
        return $.chat.whiteboard.closeAndClear;
      })
    : t(($) => {
        return $.chat.whiteboard.close;
      });
  return (
    <FullscreenPanel
      as="aside"
      fullscreen={fullscreen}
      aria-label={t(($) => {
        return $.chat.whiteboard.title;
      })}
      data-testid="chat-whiteboard"
    >
      <section
        ref={panelRef}
        tabIndex={-1}
        className="flex min-h-0 flex-1 flex-col"
      >
        <header className="flex min-h-14 shrink-0 items-center gap-1 border-b border-border px-4">
          <h2 className="min-w-0 flex-1 truncate text-sm font-medium">
            {t(($) => {
              return $.chat.whiteboard.title;
            })}
          </h2>
          <Button
            type="button"
            variant="neutral"
            size="sm"
            disabled={!hasContent || submitting}
            aria-description={
              !hasContent
                ? t(($) => {
                    return $.chat.whiteboard.empty;
                  })
                : undefined
            }
            onClick={() => {
              detach(
                submit(signal),
                Reason.DomCallback,
                "submit whiteboard image",
              );
            }}
          >
            {submitting && (
              <Loader2 className="size-4 animate-spin" aria-hidden="true" />
            )}
            {t(($) => {
              return $.chat.whiteboard.submit;
            })}
          </Button>
          <Button
            showTooltip
            type="button"
            variant="quiet"
            size="icon-sm"
            className="hidden xl:inline-flex"
            aria-label={
              fullscreen
                ? t(($) => {
                    return $.chat.whiteboard.exitFullscreen;
                  })
                : t(($) => {
                    return $.chat.whiteboard.fullscreen;
                  })
            }
            onClick={toggleFullscreen}
          >
            {fullscreen ? <Minimize size={16} /> : <Maximize size={16} />}
          </Button>
          <Button
            showTooltip
            type="button"
            variant="quiet"
            size="icon-sm"
            aria-label={closeLabel}
            onClick={() => {
              detach(close(signal), Reason.DomCallback, "close whiteboard");
            }}
          >
            <X size={16} />
          </Button>
        </header>
        <WhiteboardCanvas signals={signals} />
      </section>
    </FullscreenPanel>
  );
}
