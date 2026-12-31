import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { BROWSER_USER_ACTION_MAX_VALUE_LENGTH } from "@okouai/api-contracts/validators/browser-user-actions";
import type { BrowserUserActionResponse } from "@okouai/api-contracts/contracts/browser-user-actions";
import { cn } from "@okouai/ui";
import { Checkbox } from "@okouai/ui/components/ui/checkbox";
import { Button } from "@okouai/ui/components/ui/button";
import {
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui/components/ui/dialog";
import { IconButton } from "@okouai/ui/components/ui/icon-button";
import { Input } from "@okouai/ui/components/ui/input";
import { Textarea } from "@okouai/ui/components/ui/textarea";
import { useGet, useLastLoadable, useSet, type Loadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  AlertCircle,
  CheckCircle2,
  Globe,
  Loader2,
  X,
  XCircle,
} from "lucide-react";
import type { FormEvent, ReactNode } from "react";
import { useTranslation } from "react-i18next";

import {
  browserCheckboxSelection,
  browserInputFieldsValid,
  browserRadioSelection,
  exceedsBrowserFileLimit,
  browserSelectSelection,
  currentRangeChoice,
  type BrowserFieldDraft,
  type BrowserInputEntry,
  type BrowserUserActionRequestState,
  type BrowserUserActionSignals,
} from "../../signals/chat-page/browser-user-action-block.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import {
  ChatActionCard,
  ChatActionCardBody,
} from "./components/chat-action-card.tsx";
import {
  preventActivationOnSelection,
  startControlSelection,
} from "../components/selects-control-text.ts";
import { ChatCard } from "./components/chat-card.tsx";
import { PermissionResult } from "./components/permission-card.tsx";

export type BrowserUserActionCardVariant = "inline" | "standalone";

function BrowserActionSurface({
  children,
  variant,
}: {
  readonly children: ReactNode;
  readonly variant: BrowserUserActionCardVariant;
}) {
  return (
    <div className="@container w-full">
      {variant === "inline" ? (
        <ChatActionCard data-testid="browser-user-action-card">
          {children}
        </ChatActionCard>
      ) : (
        <ChatCard
          data-testid="browser-user-action-card"
          className="w-full p-5 sm:p-6"
        >
          {children}
        </ChatCard>
      )}
    </div>
  );
}

function ActionState({
  description,
  icon,
  title,
  variant,
}: {
  readonly description?: string;
  readonly icon: ReactNode;
  readonly title: string;
  readonly variant: BrowserUserActionCardVariant;
}) {
  if (variant === "inline") {
    return (
      <ChatActionCardBody
        role="status"
        icon={icon}
        title={title}
        description={description}
      />
    );
  }
  return (
    <div
      className="flex min-h-20 w-full flex-col justify-center gap-2 sm:flex-row sm:items-center sm:justify-between sm:gap-4"
      role="status"
    >
      <div className="flex min-w-0 max-w-full items-start gap-2.5 @[520px]:flex-1">
        <span className="mt-1 shrink-0 text-brand-text [&>svg]:size-4">
          {icon}
        </span>
        <div className="min-w-0 max-w-sm mac-window:select-text">
          <div className="text-[0.9375rem] font-medium text-foreground">
            {title}
          </div>
          {description && (
            <p className="mt-0.5 text-sm leading-5 text-muted-foreground">
              {description}
            </p>
          )}
        </div>
      </div>
    </div>
  );
}

function useBrowserInputTitle(action: BrowserUserActionResponse) {
  const { t } = useTranslation();
  return (
    action.title ??
    t(($) => {
      return $.chat.browserInput.title;
    })
  );
}

function InlineBrowserInput({
  action,
  children,
}: {
  readonly action: BrowserUserActionResponse;
  readonly children: ReactNode;
}) {
  const title = useBrowserInputTitle(action);
  return (
    <ChatActionCardBody
      icon={<Globe size={22} aria-hidden />}
      title={title}
      description={action.siteOrigin}
    >
      {children}
    </ChatActionCardBody>
  );
}

function TerminalActionState({
  action,
  variant,
}: {
  readonly action: BrowserUserActionResponse;
  readonly variant: BrowserUserActionCardVariant;
}) {
  const { t } = useTranslation();
  const cancelled = action.state === "cancelled";
  const outcome = t(($) => {
    return cancelled
      ? $.chat.browserInput.cancelled
      : $.chat.browserInput.completed;
  });
  const delivered =
    action.callbackDelivered &&
    t(($) => {
      return $.chat.browserInput.delivered;
    });
  if (variant === "inline") {
    return (
      <InlineBrowserInput action={action}>
        <div className="flex min-w-0 flex-col items-end">
          <PermissionResult allowed={!cancelled}>{outcome}</PermissionResult>
          {delivered && (
            <span className="text-xs leading-4 text-muted-foreground">
              {delivered}
            </span>
          )}
        </div>
      </InlineBrowserInput>
    );
  }
  return (
    <ActionState
      icon={
        cancelled ? (
          <XCircle size={20} />
        ) : (
          <CheckCircle2 size={20} className="text-emerald-600" />
        )
      }
      title={delivered || outcome}
      variant={variant}
    />
  );
}

function StateFromRequest({
  request,
  variant,
}: {
  readonly request: BrowserUserActionRequestState;
  readonly variant: BrowserUserActionCardVariant;
}) {
  const { t } = useTranslation();
  if (request.kind === "expired") {
    return (
      <ActionState
        icon={<AlertCircle size={22} aria-hidden />}
        title={t(($) => {
          return $.chat.browserInput.expired;
        })}
        description={t(($) => {
          return $.chat.browserInput.expiredDescription;
        })}
        variant={variant}
      />
    );
  }
  if (request.kind === "unavailable") {
    return (
      <ActionState
        icon={<AlertCircle size={22} aria-hidden />}
        title={t(($) => {
          return $.chat.browserInput.unavailable;
        })}
        description={t(($) => {
          return $.chat.browserAction.unavailableDescription;
        })}
        variant={variant}
      />
    );
  }

  const { action } = request;
  if (action.state === "stale") {
    return (
      <ActionState
        icon={<AlertCircle size={22} aria-hidden />}
        title={t(($) => {
          return $.chat.browserInput.stale;
        })}
        description={t(($) => {
          return $.chat.browserInput.staleDescription;
        })}
        variant={variant}
      />
    );
  }
  if (action.state === "uncertain") {
    return (
      <ActionState
        icon={<AlertCircle size={22} aria-hidden />}
        title={t(($) => {
          return $.chat.browserInput.uncertain;
        })}
        description={t(($) => {
          return $.chat.browserInput.uncertainDescription;
        })}
        variant={variant}
      />
    );
  }
  if (action.state === "succeeded" || action.state === "cancelled") {
    return <TerminalActionState action={action} variant={variant} />;
  }
  return null;
}

type PendingBrowserInputAction = Extract<
  BrowserUserActionResponse,
  { readonly kind: "input" }
>;

interface PendingBrowserInputRequest {
  readonly kind: "action";
  readonly action: PendingBrowserInputAction;
}

function PendingFormHeader({
  action,
}: {
  readonly action: PendingBrowserInputAction;
}) {
  const { t } = useTranslation();
  const title = useBrowserInputTitle(action);
  return (
    <div className="flex min-w-0 max-w-full items-center gap-3">
      <Globe size={16} className="mt-1 shrink-0 self-start text-brand-text" />
      <div className="min-w-0 max-w-sm mac-window:select-text">
        <h2 className="break-words text-[0.9375rem] font-medium text-foreground">
          {title}
        </h2>
        {action.reason !== undefined && (
          <p className="mt-1 whitespace-pre-wrap break-words text-sm text-muted-foreground">
            {action.reason}
          </p>
        )}
        <div className="mt-2 flex items-start gap-1.5 text-xs text-muted-foreground">
          <span className="shrink-0 font-medium text-foreground">
            {t(($) => {
              return $.chat.browserInput.site;
            })}
          </span>
          <span className="min-w-0 break-all">{action.siteOrigin}</span>
        </div>
      </div>
    </div>
  );
}

function PendingFormDestination({
  action,
  showTitle,
}: {
  readonly action: PendingBrowserInputAction;
  readonly showTitle: boolean;
}) {
  const { t } = useTranslation();
  return (
    <>
      {showTitle && <PendingFormHeader action={action} />}
      {action.fields.some((field) => {
        return field.fieldKind === "file";
      }) && (
        <p
          className="text-xs text-muted-foreground mac-window:select-text"
          role="note"
        >
          {t(($) => {
            return $.chat.browserInput.fileNotice;
          })}{" "}
          {action.siteOrigin}
        </p>
      )}
    </>
  );
}

function BrowserSavedPasswordHelp() {
  const { t } = useTranslation();
  return (
    <div className="flex min-w-0 flex-col gap-1 break-words text-xs leading-5 text-muted-foreground">
      <details>
        <summary className="w-fit cursor-default rounded-md px-1 py-1 hover:bg-gray-50 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
          {t(($) => {
            return $.chat.browserInput.savedPasswordsHelp;
          })}
        </summary>
        <div className="mt-1 flex flex-col gap-2 rounded-xl bg-gray-50 p-3 mac-window:select-text">
          <p>
            {t(($) => {
              return $.chat.browserInput.savedPasswordsHint;
            })}
          </p>
          <p>
            {t(($) => {
              return $.chat.browserInput.savedPasswordsChrome;
            })}
          </p>
          <p>
            {t(($) => {
              return $.chat.browserInput.savedPasswordsSafari;
            })}
          </p>
          <p>
            {t(($) => {
              return $.chat.browserInput.savedPasswordsSite;
            })}
          </p>
        </div>
      </details>
    </div>
  );
}

function DraftClearingState({
  signals,
  children,
}: {
  readonly signals: BrowserUserActionSignals;
  readonly children: ReactNode;
}) {
  const clearDraftRef = useSet(signals.clearDraftRef$);
  return (
    <div ref={clearDraftRef} className="contents">
      {children}
    </div>
  );
}

type PendingBrowserInputField = PendingBrowserInputAction["fields"][number];

interface BrowserControlProps {
  readonly field: PendingBrowserInputField;
  readonly draft: BrowserFieldDraft | undefined;
  readonly busy: boolean;
  readonly inputId: string;
  readonly describedBy: string;
  readonly onEdit: (edit: BrowserFieldDraft) => void;
}

function BrowserInputControl({
  field,
  draft,
  busy,
  onEdit,
  inputId,
  describedBy,
}: BrowserControlProps) {
  const required = field.required || field.control.siteRequired;
  const maxLength = Math.min(
    field.control.maxLength ?? BROWSER_USER_ACTION_MAX_VALUE_LENGTH,
    BROWSER_USER_ACTION_MAX_VALUE_LENGTH,
  );
  if (field.control.tagName === "TEXTAREA") {
    return (
      <Textarea
        id={inputId}
        name={field.key}
        aria-describedby={describedBy}
        required={required}
        minLength={field.control.minLength}
        maxLength={maxLength}
        value={draft?.text ?? ""}
        disabled={busy}
        onChange={(event) => {
          onEdit({ text: event.currentTarget.value });
        }}
      />
    );
  }
  return (
    <Input
      id={inputId}
      name={field.key}
      className={
        field.fieldKind === "date_time" ? "min-w-0 max-w-full" : undefined
      }
      type={
        field.fieldKind === "one_time_code" ? "text" : field.control.inputType
      }
      multiple={field.control.multiple}
      inputMode={field.fieldKind === "one_time_code" ? "numeric" : undefined}
      autoComplete={
        field.fieldKind === "one_time_code" ? "one-time-code" : "off"
      }
      aria-describedby={describedBy}
      required={required}
      minLength={field.control.minLength}
      maxLength={maxLength}
      pattern={field.control.pattern}
      min={
        ["number", "date_time"].includes(field.fieldKind)
          ? field.control.min
          : undefined
      }
      max={
        ["number", "date_time"].includes(field.fieldKind)
          ? field.control.max
          : undefined
      }
      step={
        ["number", "date_time"].includes(field.fieldKind)
          ? field.control.step
          : undefined
      }
      value={draft?.text ?? ""}
      disabled={busy}
      onChange={(event) => {
        onEdit({ text: event.currentTarget.value });
      }}
    />
  );
}

function BrowserFileControl({
  field,
  draft: edits,
  busy,
  inputId,
  describedBy,
  onEdit,
}: BrowserControlProps) {
  const { t } = useTranslation();
  const fingerprint = field.control.fileSetFingerprint;
  const existing = field.control.files ?? [];
  const draft = edits?.file;
  const selected = draft?.files ?? existing;
  const limit = draft && exceedsBrowserFileLimit(field, draft.files);
  return (
    <div className="flex min-w-0 flex-col gap-2">
      <Input
        key={draft ? "replace" : "untouched"}
        type="file"
        id={inputId}
        name={field.key}
        aria-describedby={describedBy}
        accept={field.control.accept}
        multiple={field.control.multiple}
        disabled={busy || !fingerprint}
        onChange={(event) => {
          if (!fingerprint) {
            return;
          }
          const files = [...(event.currentTarget.files ?? [])];
          if (files.length) {
            onEdit({ file: { files, observedFingerprint: fingerprint } });
          }
        }}
      />
      {selected.length > 0 && (
        <p className="max-w-full break-all text-xs text-muted-foreground mac-window:select-text">
          ({selected.length}){" "}
          {selected
            .map((file) => {
              return `${file.name} (${file.size} B)`;
            })
            .join(", ")}
        </p>
      )}
      {limit && (
        <p role="alert" className="text-xs text-destructive">
          {t(($) => {
            return $.chat.browserInput.fileLimit;
          })}
        </p>
      )}
      {draft && (existing.length > 0 || !field.required) && (
        <Button
          type="button"
          size="xs"
          variant="link"
          disabled={busy}
          onClick={() => {
            onEdit({ file: undefined });
          }}
        >
          {t(($) => {
            return $.chat.browserInput.fileLeave;
          })}
        </Button>
      )}
    </div>
  );
}

function selectedEnabledOptionIndices(control: HTMLSelectElement): number[] {
  return [...control.selectedOptions]
    .filter((option) => {
      return !option.disabled && option.value !== "";
    })
    .map((option) => {
      return Number(option.value);
    });
}

function BrowserSelectControl({
  field,
  draft,
  busy,
  inputId,
  describedBy,
  onEdit,
}: BrowserControlProps) {
  const options = field.control.options;
  const ready =
    options !== undefined && field.control.optionSetFingerprint !== undefined;
  const { selected, observed: siteSelected } = browserSelectSelection(
    field,
    draft?.select,
  );
  const multiple = field.control.inputType === "select-multiple";
  const required = field.required || field.control.siteRequired;
  return (
    <div className="flex flex-col items-start gap-1.5">
      <select
        id={inputId}
        name={field.key}
        aria-describedby={describedBy}
        className={cn(
          "w-full rounded-lg border border-[hsl(var(--gray-400))] bg-input px-3 py-2 text-sm text-foreground outline-none transition-colors focus:border-primary focus:ring-[3px] focus:ring-primary/10 disabled:cursor-not-allowed disabled:opacity-50",
          multiple ? "min-h-24" : "h-9",
        )}
        multiple={multiple}
        size={multiple ? Math.min(options?.length ?? 2, 5) : undefined}
        required={required}
        disabled={busy || !ready}
        value={
          multiple ? selected.map(String) : (selected[0]?.toString() ?? "")
        }
        onChange={(event) => {
          if (!field.control.optionSetFingerprint) {
            return;
          }
          const selection = selectedEnabledOptionIndices(event.currentTarget);
          if (
            selection.length === siteSelected.length &&
            selection.every((index, position) => {
              return index === siteSelected[position];
            })
          ) {
            onEdit({ select: undefined });
          } else {
            onEdit({
              select: {
                optionIndexes: selection,
                optionSetFingerprint: field.control.optionSetFingerprint,
              },
            });
          }
        }}
      >
        {!multiple && (
          <option value="" disabled={required}>
            —
          </option>
        )}
        {options?.map((option) => {
          return (
            <option
              key={option.index}
              value={String(option.index)}
              disabled={option.disabled}
            >
              {option.label || "—"}
            </option>
          );
        })}
      </select>
    </div>
  );
}

function BrowserRadioControl({
  field,
  draft,
  busy,
  inputId,
  describedBy,
  onEdit,
}: BrowserControlProps) {
  const options = field.control.radioOptions;
  const fingerprint = field.control.radioGroupFingerprint;
  if (!options || !fingerprint) {
    return null;
  }
  const { observed, edited } = browserRadioSelection(
    options,
    fingerprint,
    draft?.radio,
  );
  const choice = edited?.memberIndex ?? observed;
  const required = field.required || field.control.siteRequired;
  const firstEnabled = options.findIndex((option) => {
    return !option.disabled;
  });
  return (
    <div
      role="radiogroup"
      aria-labelledby={`${inputId}-label`}
      aria-describedby={describedBy}
      className="flex max-w-full flex-col gap-2"
    >
      {options.map((option) => {
        return (
          <label
            key={option.index}
            className="flex min-w-0 max-w-full items-start gap-2 text-sm"
          >
            <input
              id={option.index === 0 ? inputId : undefined}
              name={`browser-radio-${inputId}`}
              type="radio"
              value={String(option.index)}
              className="mt-0.5 size-4 shrink-0 accent-primary"
              checked={choice === option.index}
              required={required && option.index === firstEnabled}
              disabled={busy || option.disabled}
              onChange={() => {
                onEdit({
                  radio:
                    option.index === observed
                      ? undefined
                      : {
                          memberIndex: option.index,
                          observedSelectedIndex: observed,
                          groupFingerprint: fingerprint,
                        },
                });
              }}
            />
            <span className="min-w-0 break-words">
              {option.index + 1}. {option.label}
            </span>
          </label>
        );
      })}
    </div>
  );
}

function BrowserCheckboxControl({
  field,
  draft,
  busy,
  inputId,
  describedBy,
  onEdit,
}: BrowserControlProps) {
  const observed = field.control.checked;
  const choice = browserCheckboxSelection(field, draft?.checkbox);
  const checked = choice?.checked ?? observed === true;
  const required = field.required || field.control.siteRequired;
  return (
    <Checkbox
      id={inputId}
      name={field.key}
      aria-labelledby={`${inputId}-label`}
      aria-describedby={describedBy}
      className="mt-0.5"
      checked={checked}
      required={required}
      disabled={busy || observed === undefined}
      onCheckedChange={(nextChecked) => {
        if (observed !== undefined) {
          onEdit({
            checkbox:
              nextChecked === observed
                ? undefined
                : { checked: nextChecked, observedChecked: observed },
          });
        }
      }}
    />
  );
}

function BrowserInputFieldHeader({
  field,
  inputId,
  requirementId,
}: {
  readonly field: PendingBrowserInputField;
  readonly inputId: string;
  readonly requirementId: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex min-w-0 flex-wrap items-baseline gap-1 text-sm text-foreground">
      <label
        id={`${inputId}-label`}
        htmlFor={inputId}
        onPointerDown={startControlSelection}
        onClick={preventActivationOnSelection}
        className="min-w-0 break-words font-medium mac-window:select-text"
      >
        {field.label}
      </label>
      <span
        id={requirementId}
        className="text-xs font-normal text-muted-foreground"
      >
        {field.required || field.control.siteRequired
          ? t(($) => {
              return $.chat.browserInput.required;
            })
          : t(($) => {
              return $.chat.browserInput.optional;
            })}
      </span>
    </div>
  );
}

function BrowserRangeControl({
  field,
  draft,
  busy,
  inputId,
  describedBy,
  onEdit,
}: BrowserControlProps) {
  const { t } = useTranslation();
  const observed = field.control.rangeValue;
  if (!observed) {
    return null;
  }
  const choice = currentRangeChoice(field, draft?.range);
  const required = field.required || field.control.siteRequired;
  const choose = (value: string) => {
    onEdit({
      range:
        value === observed && !required
          ? undefined
          : {
              observedValue: observed,
              observedMin: field.control.min,
              observedMax: field.control.max,
              observedStep: field.control.step,
              value,
            },
    });
  };
  return (
    <div className="flex min-w-0 flex-col gap-2">
      <div className="flex min-w-0 items-center gap-3">
        <input
          id={inputId}
          type="range"
          className="min-w-0 flex-1 accent-primary"
          aria-describedby={describedBy}
          min={field.control.min ?? "0"}
          max={field.control.max ?? "100"}
          step={field.control.step ?? "1"}
          value={choice?.value ?? observed}
          disabled={busy}
          onChange={(event) => {
            choose(event.currentTarget.value);
          }}
        />
        <output htmlFor={inputId} className="min-w-12 text-right tabular-nums">
          {choice?.value ?? observed}
        </output>
      </div>
      {required && !choice ? (
        <Button
          type="button"
          variant="link"
          size="xs"
          className="h-auto self-start p-0 text-xs"
          disabled={busy}
          onClick={() => {
            choose(observed);
          }}
        >
          {t(($) => {
            return $.chat.browserInput.confirmRangeValue;
          })}
        </Button>
      ) : null}
    </div>
  );
}

function BrowserColorControl({
  field,
  draft,
  busy,
  inputId,
  describedBy,
  onEdit,
}: BrowserControlProps) {
  const { t } = useTranslation();
  const observed = field.control.colorValue;
  if (field.control.colorMode !== "opaque-srgb" || !observed) {
    return null;
  }
  const saved = draft?.color;
  const choice = saved?.observedColor === observed ? saved : undefined;
  const required = field.required || field.control.siteRequired;
  const choose = (value: string) => {
    onEdit({
      color:
        value === observed && !required
          ? undefined
          : { observedColor: observed, value },
    });
  };
  return (
    <div className="flex min-w-0 flex-col gap-2">
      <div className="flex min-w-0 flex-wrap items-center gap-3">
        <input
          id={inputId}
          type="color"
          className="h-10 w-16 min-w-0 rounded border border-border bg-input p-1 disabled:cursor-not-allowed"
          aria-describedby={describedBy}
          value={choice?.value ?? observed}
          disabled={busy}
          onChange={(event) => {
            choose(event.currentTarget.value);
          }}
        />
        <output
          htmlFor={inputId}
          className="min-w-0 break-all font-mono text-sm tabular-nums"
        >
          {choice?.value ?? observed}
        </output>
      </div>
      {required && !choice ? (
        <Button
          type="button"
          variant="link"
          size="xs"
          className="h-auto self-start p-0 text-xs"
          disabled={busy}
          onClick={() => {
            choose(observed);
          }}
        >
          {t(($) => {
            return $.chat.browserInput.confirmRangeValue;
          })}
        </Button>
      ) : null}
    </div>
  );
}

function BrowserInputFieldControl(props: BrowserControlProps) {
  switch (props.field.fieldKind) {
    case "color": {
      return <BrowserColorControl {...props} />;
    }
    case "range": {
      return <BrowserRangeControl {...props} />;
    }
    case "file": {
      return <BrowserFileControl {...props} />;
    }
    case "radio": {
      return <BrowserRadioControl {...props} />;
    }
    case "checkbox": {
      return <BrowserCheckboxControl {...props} />;
    }
    case "select": {
      return <BrowserSelectControl {...props} />;
    }
    default: {
      return <BrowserInputControl {...props} />;
    }
  }
}

function BrowserInputField({
  field,
  index,
  showPasswordHelp,
  ...edit
}: Omit<BrowserControlProps, "inputId" | "describedBy"> & {
  readonly index: number;
  readonly showPasswordHelp: boolean;
}) {
  const inputId = `browser-input-field-${index}`;
  const requirementId = `${inputId}-requirement`;
  const descriptionId = field.description
    ? `${inputId}-description`
    : undefined;
  const control = (
    <BrowserInputFieldControl
      {...edit}
      field={field}
      inputId={inputId}
      describedBy={
        descriptionId ? `${requirementId} ${descriptionId}` : requirementId
      }
    />
  );
  const header = (
    <BrowserInputFieldHeader
      field={field}
      inputId={inputId}
      requirementId={requirementId}
    />
  );
  const description = field.description && (
    <span
      id={descriptionId}
      className="min-w-0 break-words text-xs leading-4 text-muted-foreground mac-window:select-text"
    >
      {field.description}
    </span>
  );
  if (field.fieldKind === "checkbox") {
    return (
      <div className="flex items-start gap-2.5">
        {control}
        <div className="flex min-w-0 flex-col gap-1.5">
          {header}
          {description}
        </div>
      </div>
    );
  }
  return (
    <div className="flex flex-col gap-1.5">
      {header}
      {control}
      {description}
      {showPasswordHelp && <BrowserSavedPasswordHelp />}
    </div>
  );
}

function BrowserInputFields({
  action,
  draft,
  busy,
  onEdit,
}: {
  readonly action: PendingBrowserInputAction;
  readonly draft: ReadonlyMap<string, BrowserFieldDraft>;
  readonly busy: boolean;
  readonly onEdit: (key: string, edit: BrowserFieldDraft) => void;
}) {
  const passwordIndex = action.fields.findIndex((field) => {
    return field.fieldKind === "password";
  });
  const passwordHelpIndex =
    passwordIndex !== -1
      ? passwordIndex
      : action.fields.findIndex((field) => {
          return field.fieldKind === "username";
        });
  return (
    <div className="flex flex-col gap-4">
      {action.fields.map((field, index) => {
        return (
          <BrowserInputField
            key={field.key}
            field={field}
            showPasswordHelp={index === passwordHelpIndex}
            index={index}
            draft={draft.get(field.key)}
            busy={busy}
            onEdit={(edit) => {
              onEdit(field.key, edit);
            }}
          />
        );
      })}
    </div>
  );
}

function PendingFormActions({
  busy,
  submitting,
  cancelling,
  canSubmit,
  onCancel,
}: {
  readonly busy: boolean;
  readonly submitting: boolean;
  readonly cancelling: boolean;
  readonly canSubmit: boolean;
  readonly onCancel: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-3 border-t border-border pt-4">
      <p className="text-xs leading-5 text-muted-foreground mac-window:select-text">
        {t(($) => {
          return $.chat.browserInput.submitDescription;
        })}
      </p>
      <DialogFooter>
        <Button
          type="button"
          variant="outline"
          disabled={busy}
          onClick={onCancel}
        >
          {cancelling && <Loader2 size={16} className="animate-spin" />}
          {cancelling
            ? t(($) => {
                return $.chat.browserInput.cancelling;
              })
            : t(($) => {
                return $.chat.browserInput.cancel;
              })}
        </Button>
        <Button type="submit" disabled={busy || !canSubmit}>
          {submitting && <Loader2 size={16} className="animate-spin" />}
          {submitting
            ? t(($) => {
                return $.chat.browserInput.submitting;
              })
            : t(($) => {
                return $.chat.browserInput.submit;
              })}
        </Button>
      </DialogFooter>
    </div>
  );
}

type BrowserInputEntryLoadable = Loadable<BrowserInputEntry>;

function PendingFormPreflight({
  entry,
}: {
  readonly entry: BrowserInputEntryLoadable;
}) {
  const { t } = useTranslation();
  if (entry.state === "loading") {
    return (
      <LoadingSkeleton
        label={t(($) => {
          return $.chat.browserInput.loadingDescription;
        })}
        variant="rows"
      />
    );
  }
  if (entry.state === "hasError" || entry.data.kind !== "ready") {
    return (
      <div className="flex flex-wrap items-center gap-2" role="alert">
        <p className="text-sm text-destructive">
          {t(($) => {
            return entry.state === "hasData" && entry.data.kind === "rejected"
              ? $.chat.browserInput.applyFailed
              : $.chat.browserInput.checkFailed;
          })}
        </p>
      </div>
    );
  }
  return null;
}

/** A cancelled owner is not a failed write. */
function mutationFailed(mutation: {
  readonly state: string;
  readonly error?: unknown;
}): boolean {
  return mutation.state === "hasError" && !isAbortError(mutation.error);
}

function hasNativeBrowserInputs(action: PendingBrowserInputAction): boolean {
  return action.fields.some((field) => {
    return ["select", "checkbox", "radio", "range", "color", "file"].includes(
      field.fieldKind,
    );
  });
}

interface PendingFormProps {
  readonly signals: BrowserUserActionSignals;
  readonly request: PendingBrowserInputRequest;
  readonly showTitle?: boolean;
}

function PendingForm({ signals, request, showTitle = true }: PendingFormProps) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const draft = useGet(signals.draft$);
  // Keep the settled check while a notification re-reads the request.
  const entry = useLastLoadable(signals.entry$);
  const updateDraft = useSet(signals.updateDraft$);
  const formRef = useSet(signals.formRef$);
  const [submitLoadable, submit] = useLoadableSet(signals.submit$);
  const [cancelLoadable, cancel] = useLoadableSet(signals.cancel$);
  const submitting = submitLoadable.state === "loading";
  const cancelling = cancelLoadable.state === "loading";
  const busy = submitting || cancelling;
  const cancelFailed = mutationFailed(cancelLoadable);
  const failed = mutationFailed(submitLoadable) || cancelFailed;
  const checked =
    entry.state === "hasData" && entry.data.kind === "ready"
      ? entry.data.action
      : null;
  const activeAction = checked ?? request.action;
  const canSubmit =
    checked !== null ||
    (entry.state === "loading" && !hasNativeBrowserInputs(activeAction));
  const fieldsValid = browserInputFieldsValid(activeAction, draft);
  const submitForm = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!fieldsValid || !event.currentTarget.reportValidity()) {
      return;
    }
    detach(submit(activeAction, viewSignal), Reason.DomCallback);
  };

  return (
    <form
      ref={formRef}
      autoComplete="off"
      className="flex flex-col gap-5"
      aria-label={
        activeAction.title ??
        t(($) => {
          return $.chat.browserInput.title;
        })
      }
      onSubmit={submitForm}
    >
      <PendingFormDestination action={activeAction} showTitle={showTitle} />
      <BrowserInputFields
        action={activeAction}
        draft={draft}
        busy={busy}
        onEdit={updateDraft}
      />

      <PendingFormPreflight entry={entry} />

      {failed && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return cancelFailed
              ? $.chat.browserInput.cancelFailed
              : $.chat.browserInput.applyFailed;
          })}
        </p>
      )}

      <PendingFormActions
        busy={busy}
        submitting={submitting}
        cancelling={cancelling}
        canSubmit={canSubmit && fieldsValid}
        onCancel={() => {
          detach(cancel(viewSignal), Reason.DomCallback);
        }}
      />
    </form>
  );
}

function PendingInlineAction({
  signals,
  request,
}: {
  readonly signals: BrowserUserActionSignals;
  readonly request: PendingBrowserInputRequest;
}) {
  const refreshEntry = useSet(signals.refreshEntry$);
  const { t } = useTranslation();
  const title = useBrowserInputTitle(request.action);
  return (
    <InlineBrowserInput action={request.action}>
      <Dialog
        onOpenChange={(nextOpen) => {
          // Opening the form checks the website again.
          if (nextOpen) {
            refreshEntry();
          }
        }}
      >
        <DialogTrigger
          render={
            <Button type="button" variant="neutral" className="shrink-0 px-3">
              {t(($) => {
                return $.chat.browserInput.open;
              })}
            </Button>
          }
        />
        <DialogContent
          position="top"
          showCloseButton={false}
          contentClassName="flex flex-col gap-0 p-0"
        >
          <div className="flex items-center gap-2 border-b border-border bg-gray-50 px-4 py-2.5">
            <div className="flex min-w-0 flex-1 items-center gap-2 rounded-full border border-border bg-card px-3 py-2 text-xs font-medium text-foreground">
              <Globe size={14} className="shrink-0 text-muted-foreground" />
              <span className="min-w-0 wrap-anywhere">
                {request.action.siteOrigin}
              </span>
            </div>
            <DialogClose
              render={
                <IconButton
                  aria-label={t(($) => {
                    return $.workflows.common.close;
                  })}
                />
              }
            >
              <X size={18} className="text-muted-foreground" />
            </DialogClose>
          </div>
          <div className="flex flex-col gap-5 p-6">
            <DialogHeader className="text-left">
              <DialogTitle className="break-words mac-window:select-text">
                {title}
              </DialogTitle>
              {request.action.reason !== undefined && (
                <DialogDescription className="whitespace-pre-wrap break-words mac-window:select-text">
                  {request.action.reason}
                </DialogDescription>
              )}
            </DialogHeader>
            <PendingForm
              signals={signals}
              request={request}
              showTitle={false}
            />
          </div>
        </DialogContent>
      </Dialog>
    </InlineBrowserInput>
  );
}

function ApplyingState({
  variant,
}: {
  readonly variant: BrowserUserActionCardVariant;
}) {
  const { t } = useTranslation();
  return (
    <ActionState
      icon={<Loader2 size={22} className="animate-spin" aria-hidden />}
      title={t(($) => {
        return $.chat.browserInput.checkingOutcome;
      })}
      description={t(($) => {
        return $.chat.browserInput.checkingOutcomeDescription;
      })}
      variant={variant}
    />
  );
}

function BrowserUserActionCardContent({
  requestLoadable,
  signals,
  variant,
}: {
  readonly requestLoadable: Loadable<BrowserUserActionRequestState>;
  readonly signals: BrowserUserActionSignals;
  readonly variant: BrowserUserActionCardVariant;
}) {
  const { t } = useTranslation();
  let content: ReactNode;
  if (
    requestLoadable.state === "hasData" &&
    requestLoadable.data.kind === "action" &&
    requestLoadable.data.action.state === "applying"
  ) {
    content = <ApplyingState variant={variant} />;
  } else if (requestLoadable.state === "loading") {
    content = (
      <LoadingSkeleton
        variant={variant === "inline" ? "rows" : "fields"}
        count={variant === "inline" ? 1 : 2}
        className={
          variant === "inline" ? "grid h-full content-center p-4" : "w-full p-4"
        }
        label={t(($) => {
          return $.chat.browserAction.loading;
        })}
      />
    );
  } else if (requestLoadable.state === "hasError") {
    content = (
      <ActionState
        icon={<AlertCircle size={22} aria-hidden />}
        title={t(($) => {
          return $.chat.browserInput.loadFailed;
        })}
        description={t(($) => {
          return $.chat.browserInput.loadFailedDescription;
        })}
        variant={variant}
      />
    );
  } else if (
    requestLoadable.data.kind === "action" &&
    requestLoadable.data.action.kind === "input" &&
    requestLoadable.data.action.state === "pending"
  ) {
    const pendingRequest: PendingBrowserInputRequest = {
      kind: "action",
      action: requestLoadable.data.action,
    };
    content =
      variant === "inline" ? (
        <PendingInlineAction signals={signals} request={pendingRequest} />
      ) : (
        <PendingForm signals={signals} request={pendingRequest} />
      );
  } else {
    content = (
      <DraftClearingState signals={signals}>
        <StateFromRequest request={requestLoadable.data} variant={variant} />
      </DraftClearingState>
    );
  }
  return content;
}

export function BrowserUserActionCard({
  signals,
  variant = "inline",
}: {
  readonly signals: BrowserUserActionSignals;
  readonly variant?: BrowserUserActionCardVariant;
}) {
  // Keep the settled state while a notification re-reads it, so an open
  // dialog is not remounted by an unrelated change in the same thread.
  const requestLoadable = useLastLoadable(signals.request$);
  return (
    <BrowserActionSurface variant={variant}>
      <BrowserUserActionCardContent
        requestLoadable={requestLoadable}
        signals={signals}
        variant={variant}
      />
    </BrowserActionSurface>
  );
}

export function BrowserUserActionUnavailableCard() {
  const { t } = useTranslation();
  return (
    <BrowserActionSurface variant="standalone">
      <ActionState
        icon={<AlertCircle size={22} aria-hidden />}
        title={t(($) => {
          return $.chat.browserInput.unavailable;
        })}
        description={t(($) => {
          return $.chat.browserAction.unavailableDescription;
        })}
        variant="standalone"
      />
    </BrowserActionSurface>
  );
}
