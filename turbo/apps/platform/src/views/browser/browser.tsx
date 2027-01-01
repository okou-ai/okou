import type { ReactNode } from "react";
import { Field } from "@base-ui/react/field";
import { flushSync } from "react-dom";
import { useGet, useLoadable, useSet, type Loadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  ArrowLeft,
  ArrowRight,
  Check,
  ChevronDown,
  Globe,
  Loader2,
  Power,
  Scaling,
  SlidersHorizontal,
  Plus,
  RotateCw,
  X,
} from "lucide-react";
import {
  PanelHeader,
  PanelAction,
  PanelActions,
  PanelSeparator,
  Button,
  cn,
  IconButton,
  Input,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  ScrollArea,
  ScrollBar,
  Slider,
  Textarea,
  TransientAlert,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuTrigger,
  DropdownMenuSub,
  DropdownMenuSubTrigger,
  DropdownMenuSubContent,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui";
import {
  isBrowserOperationFailure,
  type BrowserSignals,
  type BrowserTab as BrowserTabTarget,
} from "../../signals/browser/browser.ts";
import {
  NavigationFault,
  type BrowserAddressAction,
} from "../../signals/browser/navigation/action.ts";
import { captureResolutions } from "../../signals/browser/viewer/capture.ts";
import { captureQualityPresets } from "../../signals/browser/capture-quality.ts";
import type {
  ViewerCaptureOptions,
  ViewerTransport,
  WindowSizeSync,
} from "../../signals/browser/viewer/types.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { Reason } from "../../signals/utils.ts";
import { detachBrowser as detach } from "../../signals/browser/reporting.ts";
import {
  BrowserFrameRate,
  BrowserFrameRateMenu,
} from "./browser-frame-rate.tsx";
import {
  browserBlankImg,
  browserDisconnectedImg,
} from "../okou-page/platform-assets.ts";

function BrowserOperationError({
  occurrences,
  duplicateMessage,
  className = "border-b border-divider px-3 py-2 text-sm text-muted-foreground",
}: {
  readonly occurrences: readonly (object | false | null)[];
  readonly duplicateMessage?: string;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  const failures = occurrences.filter((occurrence): occurrence is object => {
    return Boolean(occurrence);
  });
  const message =
    failures.length > 0
      ? t(($) => {
          return $.browserViewer.operationFailed;
        })
      : undefined;
  return (
    <TransientAlert
      occurrences={failures}
      hidden={message === duplicateMessage}
      className={className}
    >
      {message}
    </TransientAlert>
  );
}

function BrowserSettings({
  signals,
  disabled,
}: {
  readonly signals: BrowserSignals;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  // Keep the request owner mounted when the menu closes.
  const [captureOperation, changeCapture] = useLoadableSet(
    signals.changeCapture$,
  );
  const qualityOperation = useLoadable(signals.quality.operation$);
  const applyQuality = useSet(signals.quality.apply$);
  const closeQuality = useSet(signals.quality.close$);
  const [transportOperation, changeTransport] = useLoadableSet(
    signals.changeTransport$,
  );
  const [windowOperation, changeWindowSizeSync] = useLoadableSet(
    signals.changeWindowSizeSync$,
  );
  const [syncOperation, syncDisplay] = useLoadableSet(signals.syncDisplay$);
  // Transport replacement uses the root recovery pipeline and its current error.
  const capturePending =
    captureOperation.state === "loading" ||
    qualityOperation.state === "loading";
  const failures = [
    captureOperation,
    qualityOperation,
    windowOperation,
    syncOperation,
  ].filter((operation) => {
    return (
      operation.state === "hasError" &&
      isBrowserOperationFailure(operation.error)
    );
  });
  return (
    <>
      <DropdownMenu
        onOpenChange={(open, details) => {
          if (!open) {
            detach(
              closeQuality(details.reason === "escape-key", viewSignal),
              Reason.DomCallback,
            );
          }
        }}
      >
        <DropdownMenuTrigger
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              highlightWhenOpen
              showTooltip
              disabled={disabled}
              aria-label={t(($) => {
                return $.browserViewer.settings;
              })}
            />
          }
        >
          <SlidersHorizontal aria-hidden />
        </DropdownMenuTrigger>
        <DropdownMenuContent
          align="end"
          className="min-w-52"
          aria-label={t(($) => {
            return $.browserViewer.settings;
          })}
        >
          <CaptureSettingsMenu
            signals={signals}
            pending={capturePending}
            onChange={(value) => {
              return changeCapture(value, viewSignal);
            }}
            onApplyQuality={(value) => {
              return applyQuality(value, viewSignal);
            }}
            onCloseQuality={(cancel) => {
              return closeQuality(cancel, viewSignal);
            }}
          />
          <ResolutionSettingsMenu
            signals={signals}
            pending={capturePending}
            onChange={(value) => {
              return changeCapture(value, viewSignal);
            }}
          />
          <WindowSettingsMenu
            signals={signals}
            pending={windowOperation.state === "loading"}
            syncing={syncOperation.state === "loading"}
            onChange={(value) => {
              return changeWindowSizeSync(value, viewSignal);
            }}
            onSync={() => {
              return syncDisplay(viewSignal);
            }}
          />
          <TransportSettingsMenu
            signals={signals}
            pending={transportOperation.state === "loading"}
            onChange={(value) => {
              return changeTransport(value, viewSignal);
            }}
          />
          <BrowserFrameRateMenu signals={signals.frameRate} />
        </DropdownMenuContent>
      </DropdownMenu>
      <BrowserOperationError
        occurrences={failures}
        className="absolute right-2 top-full z-20 max-w-64 rounded-lg border border-divider bg-popover p-3 text-sm shadow-md"
      />
    </>
  );
}

function CaptureSettingsMenu({
  signals,
  pending,
  onChange,
  onApplyQuality,
  onCloseQuality,
}: {
  readonly signals: BrowserSignals;
  readonly pending: boolean;
  readonly onChange: (value: ViewerCaptureOptions) => Promise<void>;
  readonly onApplyQuality: (value: number | "draft") => Promise<void>;
  readonly onCloseQuality: (cancel: boolean) => Promise<void>;
}) {
  const { t } = useTranslation();
  const capture = useGet(signals.capture$);
  return (
    <>
      <DropdownMenuSub>
        <DropdownMenuSubTrigger>
          {t(($) => {
            return $.browserViewer.format;
          })}
        </DropdownMenuSubTrigger>
        <DropdownMenuSubContent>
          <DropdownMenuRadioGroup
            value={capture.format ?? "webp"}
            onValueChange={(format: "webp" | "jpeg" | "png") => {
              detach(onChange({ ...capture, format }), Reason.DomCallback);
            }}
          >
            {(["webp", "jpeg", "png"] as const).map((format) => {
              return (
                <DropdownMenuRadioItem
                  closeOnClick
                  key={format}
                  value={format}
                  disabled={pending}
                >
                  <span className="flex-1">
                    {format === "webp"
                      ? t(($) => {
                          return $.browserViewer.formatWebp;
                        })
                      : format === "jpeg"
                        ? t(($) => {
                            return $.browserViewer.formatJpeg;
                          })
                        : t(($) => {
                            return $.browserViewer.formatPng;
                          })}
                  </span>
                  <DropdownMenuRadioItemIndicator />
                </DropdownMenuRadioItem>
              );
            })}
          </DropdownMenuRadioGroup>
        </DropdownMenuSubContent>
      </DropdownMenuSub>
      <QualitySettingsMenu
        signals={signals}
        pending={pending}
        onApply={onApplyQuality}
        onClose={onCloseQuality}
      />
    </>
  );
}

function QualitySettingsMenu({
  signals,
  pending,
  onApply,
  onClose,
}: {
  readonly signals: BrowserSignals;
  readonly pending: boolean;
  readonly onApply: (value: number | "draft") => Promise<void>;
  readonly onClose: (cancel: boolean) => Promise<void>;
}) {
  const { t } = useTranslation();
  const capture = useGet(signals.capture$);
  const values = useGet(signals.quality.values$);
  const begin = useSet(signals.quality.begin$);
  const reset = useSet(signals.quality.reset$);
  const qualityLabel = t(($) => {
    return $.browserViewer.quality;
  });
  return (
    <DropdownMenuSub
      onOpenChange={(open, details) => {
        if (open) {
          begin();
        } else {
          detach(onClose(details.reason === "escape-key"), Reason.DomCallback);
        }
      }}
    >
      <DropdownMenuSubTrigger disabled={pending || capture.format === "png"}>
        <span className="flex-1">{qualityLabel}</span>
        {capture.format === "png" && (
          <span className="text-muted-foreground">
            {t(($) => {
              return $.browserViewer.qualityLossless;
            })}
          </span>
        )}
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent
        side="left"
        className="w-64 max-w-[var(--available-width)]"
        onKeyDown={(event) => {
          if (
            event.target instanceof HTMLInputElement &&
            (event.nativeEvent.isComposing ||
              event.keyCode === 229 ||
              (event.key !== "Escape" && event.key !== "Tab"))
          ) {
            // Text/range controls own editing keys, not menu typeahead/navigation.
            event.preventBaseUIHandler();
          }
        }}
      >
        <DropdownMenuRadioGroup
          value={values.preset}
          className="m-2 flex gap-1 rounded-lg bg-gray-50 p-1"
        >
          {captureQualityPresets.map((quality) => {
            return (
              <DropdownMenuRadioItem
                closeOnClick={false}
                key={quality}
                value={String(quality)}
                disabled={pending}
                className="min-w-0 flex-1 justify-center px-1 text-center text-xs data-checked:bg-card"
                onPointerDown={reset}
                onClick={() => {
                  detach(onApply(quality), Reason.DomCallback);
                }}
              >
                {quality === 40
                  ? t(($) => {
                      return $.browserViewer.qualitySaver;
                    })
                  : quality === 70
                    ? t(($) => {
                        return $.browserViewer.qualityBalanced;
                      })
                    : t(($) => {
                        return $.browserViewer.qualitySharper;
                      })}
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
        <QualityControls
          signals={signals}
          pending={pending}
          onApply={onApply}
        />
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function QualityControls({
  signals,
  pending,
  onApply,
}: {
  readonly signals: BrowserSignals;
  readonly pending: boolean;
  readonly onApply: (value: number | "draft") => Promise<void>;
}) {
  const { t } = useTranslation();
  const values = useGet(signals.quality.values$);
  const edit = useSet(signals.quality.edit$);
  const reset = useSet(signals.quality.reset$);
  const qualityLabel = t(($) => {
    return $.browserViewer.quality;
  });
  return (
    <Field.Root invalid={values.invalid} className="space-y-2 px-2 pb-2">
      <div className="flex items-start gap-3">
        <div className="min-w-0 flex-1 space-y-2 pt-2">
          <Slider
            min={0}
            max={100}
            step={1}
            aria-label={qualityLabel}
            value={values.slider}
            aria-busy={pending || undefined}
            onMouseDown={(event) => {
              if (event.button === 0) {
                // Let Base UI focus the range input; a track's native focus
                // would blur the numeric field and commit before release.
                event.preventDefault();
              }
            }}
            onValueChange={(value, details) => {
              if (pending) {
                // Keep keyboard focus while a capture change is still settling.
                details.cancel();
                return;
              }
              edit(String(value));
            }}
            onValueCommitted={() => {
              detach(onApply("draft"), Reason.DomCallback);
            }}
          />
          <Field.Description className="flex justify-between text-xs text-muted-foreground">
            <span>0</span>
            <span>100</span>
          </Field.Description>
        </div>
        <Input
          type="text"
          inputMode="numeric"
          aria-label={qualityLabel}
          value={values.text}
          readOnly={pending}
          aria-busy={pending || undefined}
          className="h-8 w-16 shrink-0 text-center tabular-nums"
          onChange={(event) => {
            edit(event.currentTarget.value);
          }}
          onBlur={(event) => {
            // Moving to the slider replaces the draft at its commit boundary.
            if (
              !(event.relatedTarget instanceof HTMLInputElement) ||
              event.relatedTarget.type !== "range"
            ) {
              detach(onApply("draft"), Reason.DomCallback);
            }
          }}
          onKeyDown={(event) => {
            if (event.nativeEvent.isComposing || event.keyCode === 229) {
              return;
            }
            if (event.key === "Escape") {
              reset();
            } else if (event.key === "Enter") {
              // Apply this field without activating the highlighted menu item.
              event.preventDefault();
              detach(onApply("draft"), Reason.DomCallback);
            }
          }}
        />
      </div>
      <Field.Error
        match={values.invalid}
        role="alert"
        className="text-xs text-destructive"
      >
        {t(($) => {
          return $.browserViewer.qualityInvalid;
        })}
      </Field.Error>
    </Field.Root>
  );
}

function ResolutionSettingsMenu({
  signals,
  pending,
  onChange,
}: {
  readonly signals: BrowserSignals;
  readonly pending: boolean;
  readonly onChange: (value: ViewerCaptureOptions) => Promise<void>;
}) {
  const { t } = useTranslation();
  const capture = useGet(signals.capture$);
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger>
        {t(($) => {
          return $.browserViewer.resolution;
        })}
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent>
        <DropdownMenuItem
          disabled={pending}
          onClick={() => {
            detach(
              onChange({
                format: capture.format ?? "webp",
                quality: capture.quality ?? 70,
              }),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.browserViewer.automatic;
          })}
        </DropdownMenuItem>
        {captureResolutions.map(({ width: maxWidth, height: maxHeight }) => {
          return (
            <DropdownMenuItem
              key={maxWidth}
              disabled={pending}
              onClick={() => {
                detach(
                  onChange({ ...capture, maxWidth, maxHeight }),
                  Reason.DomCallback,
                );
              }}
            >
              {maxWidth} × {maxHeight}
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function WindowSettingsMenu({
  signals,
  pending,
  syncing,
  onChange,
  onSync,
}: {
  readonly signals: BrowserSignals;
  readonly pending: boolean;
  readonly syncing: boolean;
  readonly onChange: (value: WindowSizeSync) => Promise<void>;
  readonly onSync: () => Promise<void>;
}) {
  const { t } = useTranslation();
  const mode = useGet(signals.windowSizeSync$);
  const controls = useGet(signals.controls$);
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger>
        {t(($) => {
          return $.browserViewer.windowSize;
        })}
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent>
        <DropdownMenuRadioGroup
          value={mode}
          onValueChange={(value: "off" | "initial" | "live") => {
            detach(onChange(value), Reason.DomCallback);
          }}
        >
          {(["off", "initial", "live"] as const).map((value) => {
            return (
              <DropdownMenuRadioItem
                closeOnClick
                key={value}
                value={value}
                disabled={pending || syncing}
              >
                <span className="flex-1">
                  {value === "off"
                    ? t(($) => {
                        return $.browserViewer.sizeOff;
                      })
                    : value === "initial"
                      ? t(($) => {
                          return $.browserViewer.sizeInitial;
                        })
                      : t(($) => {
                          return $.browserViewer.sizeLive;
                        })}
                </span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
        <DropdownMenuItem
          disabled={!controls.canSyncDisplay || pending || syncing}
          onClick={() => {
            detach(onSync(), Reason.DomCallback);
          }}
        >
          <Scaling size={14} />
          {t(($) => {
            return $.browserViewer.syncSize;
          })}
        </DropdownMenuItem>
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function TransportSettingsMenu({
  signals,
  pending,
  onChange,
}: {
  readonly signals: BrowserSignals;
  readonly pending: boolean;
  readonly onChange: (value: ViewerTransport) => Promise<void>;
}) {
  const { t } = useTranslation();
  const transport = useGet(signals.transport$);
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger>
        {t(($) => {
          return $.browserViewer.transport;
        })}
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent>
        <DropdownMenuRadioGroup
          value={transport}
          onValueChange={(value: ViewerTransport) => {
            detach(onChange(value), Reason.DomCallback);
          }}
        >
          {(["shared", "split"] as const).map((value) => {
            return (
              <DropdownMenuRadioItem
                closeOnClick
                key={value}
                value={value}
                disabled={pending}
              >
                <span className="flex-1">
                  {value === "shared"
                    ? t(($) => {
                        return $.browserViewer.sharedTransport;
                      })
                    : t(($) => {
                        return $.browserViewer.splitTransport;
                      })}
                </span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

interface BrowserNavigationProps {
  readonly signals: BrowserSignals;
  readonly settingsDisabled: boolean;
  readonly embedded?: boolean;
}

function isCurrentNavigationFailure(error: unknown, scope: object | null) {
  return (
    isBrowserOperationFailure(error) &&
    (!(error instanceof NavigationFault) || error.scope === scope)
  );
}

function BrowserAddress({
  signals,
  canSubmit,
  navigating,
  onSubmit,
}: {
  readonly signals: BrowserSignals;
  readonly canSubmit: boolean;
  readonly navigating: boolean;
  readonly onSubmit: (action: BrowserAddressAction) => void;
}) {
  const { t } = useTranslation();
  const address = useGet(signals.address$);
  const addressRef = useSet(signals.refs.address$);
  const beginEdit = useSet(signals.beginAddressEdit$);
  const blur = useSet(signals.blurAddress$);
  const edit = useSet(signals.editAddress$);
  const reset = useSet(signals.resetAddress$);
  const blockedSubmission = useGet(signals.addressSubmitNotice$);
  const notice =
    blockedSubmission && (!canSubmit || navigating) ? blockedSubmission : null;
  const notifySubmission = useSet(signals.notifyAddressSubmit$);
  function submit(action: BrowserAddressAction) {
    if (navigating) {
      notifySubmission("opening");
      return;
    }
    onSubmit(action);
  }
  return (
    <>
      <form
        className="flex min-w-0 flex-1"
        onSubmit={(event) => {
          event.preventDefault();
          submit("submit-address");
        }}
      >
        <Input
          ref={addressRef}
          data-browser-address
          aria-label={t(($) => {
            return $.browserViewer.address;
          })}
          placeholder={t(($) => {
            return $.browserSession.addressPlaceholder;
          })}
          className="h-8 min-w-0 flex-1"
          value={address}
          inputMode="url"
          enterKeyHint="go"
          autoCapitalize="none"
          autoCorrect="off"
          spellCheck={false}
          aria-busy={navigating}
          onFocus={() => {
            return beginEdit("focus");
          }}
          onPointerDown={() => {
            return beginEdit("interaction");
          }}
          onBeforeInput={() => {
            return beginEdit("interaction");
          }}
          onCompositionStart={() => {
            return beginEdit("interaction");
          }}
          onBlur={() => {
            return blur();
          }}
          onChange={(event) => {
            return edit(event.currentTarget.value);
          }}
          onKeyDown={(event) => {
            if (
              event.nativeEvent.isComposing ||
              event.nativeEvent.keyCode === 229
            ) {
              if (event.key === "Enter") {
                event.preventDefault();
              }
              beginEdit("interaction");
              return;
            }
            if (
              event.key === "Enter" &&
              event.ctrlKey &&
              !event.altKey &&
              !event.metaKey &&
              !event.shiftKey
            ) {
              event.preventDefault();
              submit("complete-address");
              return;
            }
            if (event.key === "Escape") {
              event.preventDefault();
              // Select the reset value after React commits the controlled input.
              flushSync(() => {
                reset();
              });
              event.currentTarget.select();
            } else if (event.key !== "Enter") {
              beginEdit("interaction");
            }
          }}
        />
      </form>
      <TransientAlert
        occurrences={notice ? [notice] : []}
        className="absolute inset-x-2 top-full z-20 mt-1 rounded-lg border border-surface-border bg-popover px-3 py-2 text-xs text-muted-foreground"
      >
        {notice
          ? t(($) => {
              return notice.kind === "opening"
                ? $.browserViewer.addressOpening
                : $.browserViewer.addressPreparing;
            })
          : null}
      </TransientAlert>
    </>
  );
}

function BrowserHistoryButtons({
  signals,
  streaming,
  navigating,
  onNavigate,
}: {
  readonly signals: BrowserSignals;
  readonly streaming: boolean;
  readonly navigating: boolean;
  readonly onNavigate: (action: "back" | "forward") => void;
}) {
  const { t } = useTranslation();
  const history = useLoadable(signals.history$);
  const entries = history.state === "hasData" ? history.data : null;
  return (
    <>
      <Button
        type="button"
        variant="quiet"
        size="icon-sm"
        showTooltip
        aria-label={t(($) => {
          return $.browserViewer.back;
        })}
        disabled={!streaming || !entries?.canGoBack || navigating}
        onClick={() => {
          onNavigate("back");
        }}
      >
        <ArrowLeft aria-hidden />
      </Button>
      <Button
        type="button"
        variant="quiet"
        size="icon-sm"
        showTooltip
        aria-label={t(($) => {
          return $.browserViewer.forward;
        })}
        disabled={!streaming || !entries?.canGoForward || navigating}
        onClick={() => {
          onNavigate("forward");
        }}
      >
        <ArrowRight aria-hidden />
      </Button>
    </>
  );
}

function BrowserNavigationErrors({
  signals,
  operation,
}: {
  readonly signals: BrowserSignals;
  readonly operation: Loadable<unknown> | { readonly state: "idle" };
}) {
  const history = useLoadable(signals.history$);
  const scope = useGet(signals.navigationScope$);
  const failures = [
    history.state === "hasError" &&
      isBrowserOperationFailure(history.error) &&
      history,
    operation.state === "hasError" &&
      isCurrentNavigationFailure(operation.error, scope) &&
      operation,
  ];
  return (
    <BrowserOperationError
      occurrences={failures}
      className="absolute inset-x-2 top-full z-20 mt-1 rounded-lg border border-surface-border bg-popover p-3 text-sm shadow-md"
    />
  );
}

// Center the 32px controls in the header, then keep that same gap at its sides.
// The address row shares the inset so both rows' last buttons stay in line.
const TOOLBAR_INSET = "px-[calc((var(--panel-header-height)-2rem)/2)]";

function BrowserNavigation({
  signals,
  settingsDisabled,
  embedded,
}: BrowserNavigationProps) {
  const { t } = useTranslation();
  const streaming = useGet(signals.streaming$);
  const canSubmitAddress = useGet(signals.canSubmitAddress$);
  const viewSignal = useViewSignal();
  const [operation, navigate] = useLoadableSet(signals.navigate$);
  const navigating = operation.state === "loading";
  return (
    <div
      className={cn(
        "relative flex min-w-0 items-center gap-1",
        embedded
          ? cn(
              "col-span-2 row-start-2 h-10 px-2.5",
              "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:col-span-1 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:col-start-2 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:row-start-1 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:h-auto group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:px-0",
            )
          : cn("shrink-0 border-b border-divider py-1.5", TOOLBAR_INSET),
      )}
    >
      <BrowserHistoryButtons
        signals={signals}
        streaming={streaming}
        navigating={navigating}
        onNavigate={(action) => {
          detach(navigate(action, viewSignal), Reason.DomCallback);
        }}
      />
      <Button
        type="button"
        variant="quiet"
        size="icon-sm"
        showTooltip
        aria-label={t(($) => {
          return $.browserViewer.reload;
        })}
        disabled={!streaming || navigating}
        onClick={() => {
          detach(navigate("reload", viewSignal), Reason.DomCallback);
        }}
      >
        <RotateCw aria-hidden />
      </Button>
      <BrowserAddress
        signals={signals}
        canSubmit={canSubmitAddress}
        navigating={navigating}
        onSubmit={(action) => {
          detach(navigate(action, viewSignal), Reason.DomCallback);
        }}
      />
      {!embedded && (
        <BrowserSettings signals={signals} disabled={settingsDisabled} />
      )}
      {/* Overlays keep the canvas box stable; layout changes are commanded. */}
      <BrowserNavigationErrors signals={signals} operation={operation} />
    </div>
  );
}

function BrowserTabIcon({
  signals,
  target,
}: {
  readonly signals: BrowserSignals;
  readonly target: BrowserTabTarget;
}) {
  const rejectFavicon = useSet(signals.rejectFavicon$);
  return (
    <span className="flex size-4 shrink-0 items-center justify-center">
      {target.faviconUrl ? (
        <img
          src={target.faviconUrl}
          alt=""
          className="size-4 object-contain"
          onError={() => {
            if (target.faviconUrl) {
              rejectFavicon(target.id, target.faviconUrl);
            }
          }}
        />
      ) : (
        <Globe size={16} />
      )}
    </span>
  );
}

function BrowserTab({
  signals,
  target,
  name,
  selected,
  selecting,
}: {
  readonly signals: BrowserSignals;
  readonly target: BrowserTabTarget;
  readonly name: string;
  readonly selected: boolean;
  readonly selecting: boolean;
}) {
  const { t } = useTranslation();
  const tabsDisabled = useGet(signals.tabsDisabled$);
  const canMutateTabs = useGet(signals.canMutateTabs$);
  const viewSignal = useViewSignal();
  const [closeOperation, closeTab] = useLoadableSet(signals.closeTab$);
  const closing = closeOperation.state === "loading";
  const triggerDisabled = tabsDisabled || selecting || closing;
  return (
    <div
      className={cn(
        "@container/browser-tab relative flex h-9 min-w-14 max-w-56 flex-1 basis-0 items-center rounded-lg pr-1 transition-colors",
        selected && "bg-state-selected",
        !triggerDisabled && [
          "group/browser-tab",
          selected ? "hover:bg-state-selected-hover" : "hover:bg-state-hover",
        ],
      )}
    >
      <Tooltip>
        <TooltipTrigger
          render={
            <TabsTrigger
              value={target.id}
              data-browser-tab-id={target.id}
              aria-label={name}
              disabled={triggerDisabled}
              className="min-w-0 flex-1 justify-start rounded-lg px-1.5 text-xs group-hover/browser-tab:text-foreground not-data-active:hover:bg-transparent data-active:bg-transparent data-active:shadow-none"
            />
          }
        >
          <BrowserTabIcon signals={signals} target={target} />
          <span className="hidden truncate @min-[5rem]/browser-tab:block">
            {name}
          </span>
        </TooltipTrigger>
        <TooltipContent>{name}</TooltipContent>
      </Tooltip>
      <IconButton
        type="button"
        data-close-target={target.id}
        aria-label={t(
          ($) => {
            return $.browserViewer.closeTab;
          },
          { title: name },
        )}
        disabled={!canMutateTabs || closing || selecting}
        className={cn(
          "size-6 shrink-0 rounded-md text-muted-foreground hover:bg-transparent",
          canMutateTabs && "group-hover/browser-tab:text-foreground",
        )}
        onClick={() => {
          detach(closeTab(target.id, viewSignal), Reason.DomCallback);
        }}
      >
        <X size={12} />
      </IconButton>
      <BrowserOperationError
        occurrences={[
          closeOperation.state === "hasError" &&
            isBrowserOperationFailure(closeOperation.error) &&
            closeOperation,
        ]}
        className="absolute left-0 top-full z-20 w-56 rounded-lg border border-divider bg-popover p-3 text-sm shadow-md"
      />
    </div>
  );
}

function BrowserTabPicker({
  signals,
  selecting,
  onSelect,
  title,
}: {
  readonly signals: BrowserSignals;
  readonly selecting: boolean;
  readonly onSelect: (tabId: string) => Promise<void>;
  readonly title: (id: string, value: string) => string;
}) {
  const { t } = useTranslation();
  const tabs = useGet(signals.tabs$);
  const selectedTabId = useGet(signals.selectedTabId$);
  const tabsDisabled = useGet(signals.tabsDisabled$);
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        data-browser-tab-picker
        render={
          <IconButton
            type="button"
            aria-label={t(($) => {
              return $.browserViewer.allTabs;
            })}
            className="size-8"
          />
        }
      >
        <ChevronDown size={15} />
      </DropdownMenuTrigger>
      <DropdownMenuContent
        align="end"
        className="w-72 max-w-[calc(100vw-1.5rem)]"
      >
        <DropdownMenuRadioGroup
          value={selectedTabId ?? null}
          onValueChange={(targetId: string) => {
            detach(onSelect(targetId), Reason.DomCallback);
          }}
        >
          {tabs.map((target) => {
            return (
              <DropdownMenuRadioItem
                key={target.id}
                value={target.id}
                closeOnClick
                disabled={tabsDisabled || selecting}
              >
                <BrowserTabIcon signals={signals} target={target} />
                <span className="min-w-0 flex-1 truncate">
                  {title(target.id, target.title)}
                </span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function BrowserNewTabButton({
  signals,
  creating,
  onCreate,
}: {
  readonly signals: BrowserSignals;
  readonly creating: boolean;
  readonly onCreate: () => Promise<string>;
}) {
  const { t } = useTranslation();
  const canCreateTab = useGet(signals.canCreateTab$);
  return (
    <Button
      data-browser-new-tab
      type="button"
      variant="quiet"
      size="icon-sm"
      showTooltip
      aria-label={t(($) => {
        return $.browserViewer.newTab;
      })}
      disabled={!canCreateTab || creating}
      onClick={() => {
        detach(onCreate(), Reason.DomCallback);
      }}
    >
      <Plus aria-hidden />
    </Button>
  );
}

function useBrowserTabTitle(signals: BrowserSignals) {
  const { t } = useTranslation();
  const selectedTabId = useGet(signals.selectedTabId$);
  const navigation = useGet(signals.navigation$);
  return (id: string, value: string) => {
    return (selectedTabId === id && navigation?.url === "about:blank") ||
      value === "about:blank"
      ? t(($) => {
          return $.browserSession.blankTabTitle;
        })
      : value ||
          t(($) => {
            return $.browserViewer.untitledTab;
          });
  };
}

function BrowserTabMenuRow({
  signals,
  target,
  name,
  selected,
  selecting,
  onSelect,
}: {
  readonly signals: BrowserSignals;
  readonly target: BrowserTabTarget;
  readonly name: string;
  readonly selected: boolean;
  readonly selecting: boolean;
  readonly onSelect: (tabId: string) => Promise<void>;
}) {
  const { t } = useTranslation();
  const tabsDisabled = useGet(signals.tabsDisabled$);
  const canMutateTabs = useGet(signals.canMutateTabs$);
  const viewSignal = useViewSignal();
  const [closeOperation, closeTab] = useLoadableSet(signals.closeTab$);
  const closing = closeOperation.state === "loading";
  const disabled = tabsDisabled || selecting || closing;
  return (
    <div
      className={cn(
        "relative flex items-center rounded-lg",
        selected && "bg-state-selected text-selected-foreground",
      )}
    >
      <PopoverClose
        render={
          <PopoverItem
            data-browser-tab-id={target.id}
            className="min-w-0 flex-1 text-inherit"
            aria-current={selected || undefined}
            disabled={disabled}
            onClick={() => {
              detach(onSelect(target.id), Reason.DomCallback);
            }}
          />
        }
      >
        <BrowserTabIcon signals={signals} target={target} />
        <span className="min-w-0 flex-1 truncate" dir="auto">
          {name}
        </span>
        {selected && <Check aria-hidden className="ml-auto shrink-0" />}
      </PopoverClose>
      <PanelAction
        data-close-target={target.id}
        showTooltip={false}
        className="shrink-0 text-muted-foreground hover:text-foreground"
        disabled={!canMutateTabs || closing || selecting}
        aria-label={t(
          ($) => {
            return $.browserViewer.closeTab;
          },
          { title: name },
        )}
        onClick={() => {
          detach(closeTab(target.id, viewSignal), Reason.DomCallback);
        }}
      >
        <X aria-hidden />
      </PanelAction>
      <BrowserOperationError
        occurrences={[
          closeOperation.state === "hasError" &&
            isBrowserOperationFailure(closeOperation.error) &&
            closeOperation,
        ]}
        className="absolute left-0 top-full z-20 w-56 rounded-lg border border-divider bg-popover p-3 text-sm shadow-md"
      />
    </div>
  );
}

function BrowserTabDropdown({
  signals,
  selecting,
  creating,
  onSelect,
  onCreate,
}: {
  readonly signals: BrowserSignals;
  readonly selecting: boolean;
  readonly creating: boolean;
  readonly onSelect: (tabId: string) => Promise<void>;
  readonly onCreate: () => Promise<string>;
}) {
  const { t } = useTranslation();
  const tabs = useGet(signals.tabs$);
  const selectedTabId = useGet(signals.selectedTabId$);
  const canCreateTab = useGet(signals.canCreateTab$);
  const title = useBrowserTabTitle(signals);
  const activeTab =
    tabs.find((tab) => {
      return tab.id === selectedTabId;
    }) ?? tabs[0];
  const activeTitle = activeTab
    ? title(activeTab.id, activeTab.title)
    : t(($) => {
        return $.browserViewer.noTabs;
      });
  return (
    <Popover>
      <PopoverTrigger
        render={
          <Button
            type="button"
            size="sm"
            variant="quiet"
            highlightWhenOpen
            data-browser-tab-picker
            aria-label={t(($) => {
              return $.browserViewer.allTabs;
            })}
            className="min-w-0 max-w-full shrink justify-start gap-1.5 overflow-hidden px-2"
          />
        }
      >
        {activeTab ? (
          <BrowserTabIcon signals={signals} target={activeTab} />
        ) : (
          <Globe
            size={16}
            aria-hidden
            className="shrink-0 text-muted-foreground"
          />
        )}
        <span className="min-w-0 truncate" dir="auto">
          {activeTitle}
        </span>
        {tabs.length > 1 && (
          <span
            aria-hidden
            className="shrink-0 rounded-md border border-divider bg-gray-50 px-1.5 text-[11px] leading-4 font-medium tabular-nums text-muted-foreground"
          >
            {tabs.length}
          </span>
        )}
        <ChevronDown
          aria-hidden
          className="size-3.5 shrink-0 text-muted-foreground"
        />
      </PopoverTrigger>
      <PopoverContent
        align="start"
        className="w-72 max-w-[calc(100vw-1.5rem)] p-1 text-sm"
      >
        <ScrollArea.Root>
          <ScrollArea.Viewport
            focusable={false}
            className="max-h-[50vh] overscroll-contain"
          >
            <ScrollArea.Content style={{ minWidth: 0 }}>
              {tabs.length === 0 ? (
                <p className="px-2 py-2 text-xs text-muted-foreground">
                  {t(($) => {
                    return $.browserViewer.noTabs;
                  })}
                </p>
              ) : (
                tabs.map((target) => {
                  return (
                    <BrowserTabMenuRow
                      key={target.id}
                      signals={signals}
                      target={target}
                      name={title(target.id, target.title)}
                      selected={selectedTabId === target.id}
                      selecting={selecting}
                      onSelect={onSelect}
                    />
                  );
                })
              )}
            </ScrollArea.Content>
          </ScrollArea.Viewport>
          <ScrollBar />
        </ScrollArea.Root>
        <div role="separator" className="my-1 h-px bg-divider" />
        <PopoverClose
          render={
            <PopoverItem
              disabled={!canCreateTab || creating}
              onClick={() => {
                detach(onCreate(), Reason.DomCallback);
              }}
            />
          }
        >
          <Plus aria-hidden />
          <span>
            {t(($) => {
              return $.browserViewer.newTab;
            })}
          </span>
        </PopoverClose>
      </PopoverContent>
    </Popover>
  );
}

function BrowserEmbeddedHeader({
  signals,
  actions,
  presence,
  onStop,
  settingsDisabled,
  selecting,
  creating,
  onSelect,
  onCreate,
}: {
  readonly signals: BrowserSignals;
  readonly actions: ReactNode;
  readonly presence: ReactNode;
  readonly onStop?: () => void;
  readonly settingsDisabled: boolean;
  readonly selecting: boolean;
  readonly creating: boolean;
  readonly onSelect: (tabId: string) => Promise<void>;
  readonly onCreate: () => Promise<string>;
}) {
  const { t } = useTranslation();
  const toolbarRef = useSet(signals.refs.toolbar$);
  const tabsRef = useSet(signals.refs.tabs$);
  const actionsRef = useSet(signals.refs.toolbarActions$);
  return (
    <div
      ref={toolbarRef}
      data-browser-toolbar
      className={cn(
        "relative z-10 grid shrink-0 grid-cols-[minmax(0,1fr)_auto] border-b border-divider bg-background",
        "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:h-(--panel-header-height)",
        "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:grid-cols-[minmax(0,auto)_minmax(14rem,1fr)_auto]",
        "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:items-center",
        "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:gap-1",
        "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:px-2",
      )}
    >
      <div
        ref={tabsRef}
        className={cn(
          "col-start-1 row-start-1 flex h-(--panel-header-height) min-w-0 items-center border-b border-divider pr-1 pl-2 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
          "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:h-auto group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:max-w-52 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:border-b-0 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:px-0",
        )}
      >
        <span className="hidden min-w-0 shrink items-center gap-1.5 px-2 text-sm text-muted-foreground group-not-has-[[data-panel-tab-row]]/panel-frame:@xl/browser-header:flex">
          <Globe size={16} aria-hidden className="shrink-0" />
          <span className="truncate">
            {t(($) => {
              return $.browserSession.title;
            })}
          </span>
        </span>
        <span
          aria-hidden
          className="hidden shrink-0 text-muted-foreground group-not-has-[[data-panel-tab-row]]/panel-frame:@xl/browser-header:inline"
        >
          /
        </span>
        <BrowserTabDropdown
          signals={signals}
          selecting={selecting}
          creating={creating}
          onSelect={onSelect}
          onCreate={onCreate}
        />
        <PanelSeparator className="hidden group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:inline-block" />
      </div>
      <BrowserNavigation
        embedded
        signals={signals}
        settingsDisabled={settingsDisabled}
      />
      <div
        ref={actionsRef}
        className={cn(
          "col-start-2 row-start-1 flex h-(--panel-header-height) shrink-0 items-center gap-1 border-b border-divider pr-2 pl-1 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
          "group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:col-start-3 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:h-auto group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:border-b-0 group-has-[[data-panel-tab-row]]/panel-frame:@[48rem]/browser-header:px-0",
        )}
      >
        {presence}
        <PanelActions>
          <BrowserNewTabButton
            signals={signals}
            creating={creating}
            onCreate={onCreate}
          />
          <BrowserSettings signals={signals} disabled={settingsDisabled} />
          {onStop && (
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              showTooltip
              aria-label={t(($) => {
                return $.browserSession.stop;
              })}
              className="hover:bg-destructive/10 hover:text-destructive"
              onClick={onStop}
            >
              <Power aria-hidden />
            </Button>
          )}
        </PanelActions>
        {actions && (
          <>
            <PanelSeparator />
            {actions}
          </>
        )}
      </div>
    </div>
  );
}

function BrowserTabs({
  signals,
  actions,
  selecting,
  creating,
  onSelect,
  onCreate,
}: {
  readonly signals: BrowserSignals;
  readonly actions: ReactNode;
  readonly selecting: boolean;
  readonly creating: boolean;
  readonly onSelect: (tabId: string) => Promise<void>;
  readonly onCreate: () => Promise<string>;
}) {
  const tabs = useGet(signals.tabs$);
  const selectedTabId = useGet(signals.selectedTabId$);
  const layout = useGet(signals.tabLayout$);
  const toolbarRef = useSet(signals.refs.toolbar$);
  const tabsRef = useSet(signals.refs.tabs$);
  const actionsRef = useSet(signals.refs.toolbarActions$);
  const title = useBrowserTabTitle(signals);
  return (
    <PanelHeader
      render={<div />}
      ref={toolbarRef}
      data-browser-toolbar
      className={cn("h-(--panel-header-height) gap-1 py-0", TOOLBAR_INSET)}
    >
      <div
        data-browser-tab-budget
        className="flex min-w-0 flex-1 items-center gap-1"
      >
        <TooltipProvider delay={200}>
          <TabsList
            ref={tabsRef}
            variant="plain"
            className="h-9 min-w-0 flex-1 justify-start gap-1 rounded-none bg-transparent p-0"
          >
            {layout.items.map(({ target }) => {
              const name = title(target.id, target.title);
              return (
                <BrowserTab
                  key={target.id}
                  signals={signals}
                  target={
                    tabs.find((tab) => {
                      return tab.id === target.id;
                    }) ?? target
                  }
                  name={name}
                  selected={selectedTabId === target.id}
                  selecting={selecting}
                />
              );
            })}
          </TabsList>
        </TooltipProvider>
        {layout.overflow && (
          <BrowserTabPicker
            signals={signals}
            selecting={selecting}
            onSelect={onSelect}
            title={title}
          />
        )}
      </div>
      <BrowserNewTabButton
        signals={signals}
        creating={creating}
        onCreate={onCreate}
      />
      {actions && (
        <PanelActions ref={actionsRef}>
          <PanelSeparator />
          {actions}
        </PanelActions>
      )}
    </PanelHeader>
  );
}

function useBrowserRecovery(signals: BrowserSignals) {
  const recoveryOperation = useLoadable(signals.recoveryOperation$);
  const displayRecovery = useGet(signals.displayRecovery$);
  const navigationScope = useGet(signals.navigationScope$);
  const [retryOperation, retryImage] = useLoadableSet(signals.retryImage$);
  const [reconnectOperation, reconnect] = useLoadableSet(signals.reconnect$);
  const [reloadOperation, navigate] = useLoadableSet(signals.navigate$);
  const recovering = recoveryOperation.state === "loading";
  const pending =
    recovering ||
    retryOperation.state === "loading" ||
    reloadOperation.state === "loading" ||
    reconnectOperation.state === "loading";
  // The current runtime presents connection failures. Action loadables retain
  // only local command feedback; an old Reconnect must not become current again.
  const failures = [
    displayRecovery,
    !recovering &&
      retryOperation.state === "hasError" &&
      isBrowserOperationFailure(retryOperation.error) &&
      retryOperation,
    reloadOperation.state === "hasError" &&
      isCurrentNavigationFailure(reloadOperation.error, navigationScope) &&
      reloadOperation,
  ];
  return {
    pending,
    failures,
    recovering,
    retryImage,
    reconnect,
    navigate,
  };
}

export function BrowserLoadingStatus({
  signals,
  className,
}: {
  readonly signals: BrowserSignals;
  readonly className?: string;
}) {
  const recovery = useLoadable(signals.recoveryOperation$);
  const presentation = useGet(signals.presentation$);
  const { t } = useTranslation();
  const recovering = recovery.state === "loading";
  return recovering || presentation.loadingPreview ? (
    <span
      role="status"
      className={cn(
        "inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap",
        className,
      )}
    >
      <Loader2 size={12} aria-hidden className="animate-spin" />
      {t(($) => {
        return recovering
          ? $.browserViewer.reconnecting
          : $.browserViewer.updatingView;
      })}
    </span>
  ) : null;
}

function BrowserRecoveryActions({
  signals,
  recovery,
  creating,
  onCreate,
}: {
  readonly signals: BrowserSignals;
  readonly recovery: ReturnType<typeof useBrowserRecovery>;
  readonly creating: boolean;
  readonly onCreate: () => Promise<string>;
}) {
  const { t } = useTranslation();
  const controls = useGet(signals.controls$);
  const viewSignal = useViewSignal();
  const { pending, retryImage, reconnect, navigate } = recovery;
  return (
    <>
      {controls.canReload ? (
        <Button
          // A press on another recovery action must not finish as a reload.
          key="reload"
          type="button"
          variant="neutral"
          size="sm"
          disabled={pending}
          onClick={() => {
            detach(navigate("reload", viewSignal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.browserViewer.reload;
          })}
        </Button>
      ) : controls.showImageRetry ? (
        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={!controls.canRetryImage || pending}
          onClick={() => {
            detach(retryImage(viewSignal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.browserViewer.retryImage;
          })}
        </Button>
      ) : (
        controls.showRecovery && (
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={pending}
            onClick={() => {
              detach(reconnect(viewSignal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.browserViewer.reconnect;
            })}
          </Button>
        )
      )}
      {controls.showEmptyCreate && (
        <Button
          type="button"
          size="sm"
          disabled={!controls.canCreate || creating}
          onClick={() => {
            detach(onCreate(), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.browserViewer.newTab;
          })}
        </Button>
      )}
    </>
  );
}

function useBrowserStatusText(signals: BrowserSignals, recovering: boolean) {
  const { t } = useTranslation();
  const controls = useGet(signals.controls$);
  const presentation = useGet(signals.presentation$);
  return recovering || presentation.status === "connecting"
    ? t(($) => {
        return $.browserViewer.connecting;
      })
    : presentation.status === "paused"
      ? t(($) => {
          return $.browserViewer.paused;
        })
      : controls.empty
        ? t(($) => {
            return $.browserViewer.noTabs;
          })
        : presentation.status === "disconnected"
          ? t(($) => {
              return $.browserViewer.disconnected;
            })
          : t(($) => {
              return $.browserViewer.unavailable;
            });
}

function BrowserStatusVisual({
  connecting,
  paused,
  empty,
}: {
  readonly connecting: boolean;
  readonly paused: boolean;
  readonly empty: boolean;
}) {
  if (connecting) {
    return <Loader2 size={20} className="animate-spin" />;
  }
  if (paused) {
    return null;
  }
  return (
    <img
      src={empty ? browserBlankImg : browserDisconnectedImg}
      alt=""
      role="presentation"
      className="h-24 w-36 object-contain"
    />
  );
}

function BrowserStatus({
  signals,
  creating,
  contentVisible,
  onCreate,
}: {
  readonly signals: BrowserSignals;
  readonly creating: boolean;
  readonly contentVisible: boolean;
  readonly onCreate: () => Promise<string>;
}) {
  const controls = useGet(signals.controls$);
  const presentation = useGet(signals.presentation$);
  const recovery = useBrowserRecovery(signals);
  const { failures, recovering } = recovery;
  const text = useBrowserStatusText(signals, recovering);
  const { error } = presentation;
  const showStatus =
    !contentVisible && !(recovering && presentation.retainedFrame);
  return (
    <div
      role={showStatus ? "status" : undefined}
      className={
        showStatus
          ? "absolute inset-0 flex flex-col items-center justify-center gap-3 bg-background px-5 text-center text-sm text-muted-foreground"
          : "contents"
      }
    >
      {showStatus && (
        <BrowserStatusVisual
          connecting={recovering || presentation.status === "connecting"}
          paused={presentation.status === "paused"}
          empty={controls.empty}
        />
      )}
      {showStatus && <p>{text}</p>}
      {showStatus && !recovering && error && error.message !== text && (
        <p role="alert" className="max-w-md break-words">
          {error.message}
        </p>
      )}
      {showStatus && (
        <BrowserRecoveryActions
          signals={signals}
          recovery={recovery}
          creating={creating}
          onCreate={onCreate}
        />
      )}
      {/* Keep notice ownership stable when status gives way to live content. */}
      <BrowserOperationError
        occurrences={failures}
        duplicateMessage={showStatus ? error?.message : undefined}
        className={
          showStatus
            ? "text-sm"
            : "absolute inset-x-3 top-3 z-10 rounded-lg border border-divider bg-popover p-3 text-sm shadow-md"
        }
      />
    </div>
  );
}

function BrowserClipboard({ signals }: { readonly signals: BrowserSignals }) {
  const { t } = useTranslation();
  const clipboard = useGet(signals.clipboardRecovery$);
  const viewSignal = useViewSignal();
  const [copyOperation, copyClipboard] = useLoadableSet(signals.copyClipboard$);
  const dismiss = useSet(signals.dismissClipboardRecovery$);
  if (!clipboard) {
    return null;
  }
  return (
    <div
      role="status"
      className="absolute inset-x-3 bottom-3 z-10 flex flex-col gap-2 rounded-lg border border-divider bg-popover p-3 text-sm shadow-md"
    >
      <p>
        {clipboard.text
          ? t(($) => {
              return $.browserViewer.copyRecovery;
            })
          : t(($) => {
              return $.browserViewer.copyUnavailable;
            })}
      </p>
      {clipboard.text !== null && (
        <Textarea
          data-browser-clipboard
          aria-label={t(($) => {
            return $.browserViewer.copiedText;
          })}
          value={clipboard.text}
          readOnly
          onFocus={(event) => {
            return event.currentTarget.select();
          }}
        />
      )}
      <BrowserOperationError
        occurrences={[
          copyOperation.state === "hasError" &&
            isBrowserOperationFailure(copyOperation.error) &&
            copyOperation,
        ]}
        className="text-sm"
      />
      <div className="flex justify-end gap-2">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          onClick={() => {
            return dismiss();
          }}
        >
          {t(($) => {
            return $.browserViewer.dismiss;
          })}
        </Button>
        {clipboard.text !== null && (
          <Button
            type="button"
            size="sm"
            disabled={copyOperation.state === "loading"}
            onClick={() => {
              detach(copyClipboard(viewSignal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.browserViewer.copyText;
            })}
          </Button>
        )}
      </div>
    </div>
  );
}

/** Product presentation and state belong to Platform; each graph owns its mounted browser. */
// React restores input properties after events, so render the applied native type.
function BrowserInput({ signals }: { readonly signals: BrowserSignals }) {
  const { t } = useTranslation();
  const streaming = useGet(signals.streaming$);
  const type = useGet(signals.proxyType$);
  const inputRef = useSet(signals.refs.input$);
  return (
    <form className="contents">
      <Input
        ref={inputRef}
        data-browser-input
        aria-label={t(($) => {
          return $.browserViewer.remoteInput;
        })}
        disabled={!streaming}
        type={type}
        inputMode="text"
        enterKeyHint="enter"
        autoComplete="off"
        autoCorrect="off"
        autoCapitalize="none"
        spellCheck={false}
        className="pointer-events-none absolute left-0 top-0 h-px min-h-0 w-px overflow-hidden rounded-none border-0 p-0 text-base opacity-0 shadow-none"
      />
    </form>
  );
}

function BrowserContent({
  signals,
  selectedTabId,
  operations,
  creating,
  onCreate,
  presence,
  placeholder,
}: {
  readonly signals: BrowserSignals;
  readonly selectedTabId: string | null;
  readonly operations: readonly (
    Loadable<unknown> | { readonly state: "idle" }
  )[];
  readonly creating: boolean;
  readonly onCreate: () => Promise<string>;
  readonly presence: ReactNode;
  readonly placeholder?: ReactNode;
}) {
  const { t } = useTranslation();
  const canvasVisible = useGet(signals.canvasVisible$);
  const contentVisible = useGet(signals.contentVisible$);
  const showBlankPage = useGet(signals.showBlankPage$);
  const streaming = useGet(signals.streaming$);
  const imageRecovery = useGet(signals.imageRecovery$);
  const surfaceRef = useSet(signals.refs.surface$);
  const canvasRef = useSet(signals.refs.canvas$);
  return (
    <TabsContent
      keepMounted
      value={selectedTabId}
      tabIndex={-1}
      className="relative min-h-0 flex-1"
    >
      <BrowserOperationError
        occurrences={operations.filter((operation) => {
          return (
            operation.state === "hasError" &&
            isBrowserOperationFailure(
              operation.error,
              imageRecovery !== null || streaming,
            )
          );
        })}
        className="absolute inset-x-3 top-3 z-20 rounded-lg border border-surface-border bg-popover p-3 text-sm shadow-md"
      />
      <div
        ref={surfaceRef}
        data-browser-surface
        tabIndex={-1}
        className="relative h-full w-full touch-none overflow-hidden"
      >
        <canvas
          ref={canvasRef}
          data-browser-canvas
          role="img"
          aria-label={t(($) => {
            return $.browserViewer.liveView;
          })}
          aria-hidden={!canvasVisible}
          className="block h-full w-full object-contain"
        />
        <BrowserInput signals={signals} />
        <BrowserFrameRate signals={signals.frameRate} />
      </div>
      {placeholder ?? (
        <BrowserStatus
          signals={signals}
          creating={creating}
          contentVisible={contentVisible}
          onCreate={onCreate}
        />
      )}
      {showBlankPage && (
        <div className="absolute inset-0 bg-background">
          <BrowserBlankPage />
        </div>
      )}
      <div className="pointer-events-none absolute inset-0 z-10">
        {presence}
      </div>
      <BrowserClipboard signals={signals} />
    </TabsContent>
  );
}

export function Browser({
  embedded,
  signals,
  actions,
  onStop,
  presence,
  placeholder,
}: {
  readonly embedded?: boolean;
  readonly signals: BrowserSignals;
  readonly actions: ReactNode;
  readonly onStop?: () => void;
  readonly presence: ReactNode;
  /** Paused content uses the real surface geometry before Browser creation. */
  readonly placeholder?: ReactNode;
}) {
  const { t } = useTranslation();
  const selectedTabId = useGet(signals.selectedTabId$);
  const viewSignal = useViewSignal();
  const rootRef = useSet(signals.refs.root$);
  const [selectOperation, selectTab] = useLoadableSet(signals.selectTab$);
  // Both New tab entry points share one request owner to prevent duplicate creation.
  const [createOperation, createTab] = useLoadableSet(signals.createTab$);
  const handleSelectTab = (tabId: string) => {
    return selectTab(tabId, viewSignal);
  };
  const handleCreateTab = () => {
    return createTab(viewSignal);
  };
  return (
    <Tabs
      render={<section />}
      ref={rootRef}
      value={selectedTabId}
      onValueChange={(value) => {
        if (typeof value === "string" && selectOperation.state !== "loading") {
          detach(selectTab(value, viewSignal), Reason.DomCallback);
        }
      }}
      data-browser-viewer
      className="@container/browser-header relative isolate flex min-h-0 w-full flex-1 flex-col overflow-hidden bg-background text-foreground"
      aria-label={t(($) => {
        return $.browserViewer.browser;
      })}
    >
      {embedded ? (
        <BrowserEmbeddedHeader
          signals={signals}
          actions={actions}
          presence={presence}
          onStop={onStop}
          settingsDisabled={placeholder !== undefined}
          selecting={selectOperation.state === "loading"}
          creating={createOperation.state === "loading"}
          onSelect={handleSelectTab}
          onCreate={handleCreateTab}
        />
      ) : (
        <>
          <BrowserTabs
            signals={signals}
            actions={actions}
            selecting={selectOperation.state === "loading"}
            creating={createOperation.state === "loading"}
            onSelect={handleSelectTab}
            onCreate={handleCreateTab}
          />
          <BrowserNavigation
            signals={signals}
            settingsDisabled={placeholder !== undefined}
          />
        </>
      )}
      <BrowserContent
        signals={signals}
        selectedTabId={selectedTabId}
        operations={[selectOperation, createOperation]}
        creating={createOperation.state === "loading"}
        onCreate={handleCreateTab}
        presence={embedded ? null : presence}
        placeholder={placeholder}
      />
    </Tabs>
  );
}

function BrowserBlankPage() {
  const { t } = useTranslation();
  return (
    <div className="flex h-full flex-col items-center justify-center px-8 pb-10 text-center">
      <img
        src={browserBlankImg}
        alt=""
        role="presentation"
        className="h-24 w-36 object-contain"
      />
      <p className="mt-3 text-sm font-medium text-foreground">
        {t(($) => {
          return $.browserSession.blankPage.title;
        })}
      </p>
      <p className="mt-1 max-w-72 text-xs leading-5 text-muted-foreground">
        {t(($) => {
          return $.browserSession.blankPage.description;
        })}
      </p>
    </div>
  );
}
