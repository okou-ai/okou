import {
  mcpElicitationFieldOptions,
  type McpElicitationContentValue,
  type McpElicitationField,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  Badge,
  Button,
  Checkbox,
  Input,
  Radio,
  RadioGroup,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  cn,
} from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  AlertCircle,
  CheckCircle2,
  ClipboardList,
  Loader2,
  XCircle,
} from "lucide-react";
import type { FormEvent, KeyboardEvent } from "react";
import { useTranslation } from "react-i18next";

import type {
  ElicitationActionSignals,
  ElicitationSubmittedOutcome,
} from "../../signals/chat-page/elicitation-action-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { Link } from "../router/link.tsx";
import { ChatCard } from "./components/chat-card.tsx";

export type ElicitationActionCardVariant = "inline" | "standalone";

const COMPACT_RADIO_OPTION_LIMIT = 5;

export function ElicitationActionCard({
  signals,
  variant = "inline",
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant?: ElicitationActionCardVariant;
}) {
  return (
    <div
      className={
        variant === "standalone"
          ? "@container w-full"
          : "@container w-full max-w-xl"
      }
    >
      <ChatCard
        data-testid="elicitation-action-card"
        className={cn(
          "w-full",
          variant === "standalone" ? "p-5 sm:p-6" : "p-4",
        )}
      >
        <ElicitationActionCardBody signals={signals} variant={variant} />
      </ChatCard>
    </div>
  );
}

function ElicitationActionCardBody({
  signals,
  variant,
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant: ElicitationActionCardVariant;
}) {
  const receiptLoadable = useLoadable(signals.receipt$);
  const lastReceipt = useLastLoadable(signals.receipt$);

  if (receiptLoadable.state === "loading" && lastReceipt.state !== "hasData") {
    return <ElicitationCardLoading />;
  }
  if (receiptLoadable.state === "hasError" && lastReceipt.state !== "hasData") {
    return <ElicitationCardLoadError />;
  }

  const receipt =
    receiptLoadable.state === "hasData"
      ? receiptLoadable.data
      : lastReceipt.state === "hasData"
        ? lastReceipt.data
        : "pending";

  return (
    <ElicitationCardContent
      signals={signals}
      variant={variant}
      receipt={receipt}
    />
  );
}

function ElicitationCardLoading() {
  return (
    <div
      data-testid="elicitation-action-card-loading"
      className="flex min-h-20 w-full items-center justify-center"
    >
      <Loader2 className="h-5 w-5 animate-spin text-muted-foreground" />
    </div>
  );
}

function ElicitationCardLoadError() {
  const { t } = useTranslation();
  return (
    <div
      data-testid="elicitation-action-card-error"
      className="flex items-center gap-3"
      role="alert"
    >
      <AlertCircle className="h-5 w-5 shrink-0 text-destructive" />
      <div className="min-w-0 text-sm leading-5 text-muted-foreground">
        {t(($) => {
          return $.chat.elicitation.loadFailed;
        })}
      </div>
    </div>
  );
}

function ElicitationCardHeader({
  source,
  title,
  message,
}: {
  readonly source?: string;
  readonly title?: string;
  readonly message: string;
}) {
  const { t } = useTranslation();
  const resolvedTitle =
    title ??
    t(($) => {
      return $.chat.elicitation.defaultTitle;
    });

  return (
    <div className="flex items-start gap-3">
      <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-muted-foreground">
        <ClipboardList className="h-4 w-4" aria-hidden="true" />
      </div>
      <div className="min-w-0 flex-1 space-y-1">
        <div className="flex flex-wrap items-center gap-2">
          <h3 className="text-[0.9375rem] font-medium leading-5 text-foreground">
            {resolvedTitle}
          </h3>
          {source && (
            <Badge className="max-w-full truncate text-xs font-medium text-muted-foreground">
              {source}
            </Badge>
          )}
        </div>
        <p className="whitespace-pre-wrap break-words text-sm leading-5 text-muted-foreground">
          {message}
        </p>
      </div>
    </div>
  );
}

function ElicitationSubmittedBanner({
  outcome,
  threadId,
  variant,
}: {
  readonly outcome: ElicitationSubmittedOutcome;
  readonly threadId: string;
  readonly variant: ElicitationActionCardVariant;
}) {
  const { t } = useTranslation();
  const isDeclined = outcome === "declined";
  const label = isDeclined
    ? t(($) => {
        return $.chat.elicitation.declined;
      })
    : t(($) => {
        return $.chat.elicitation.submitted;
      });

  return (
    <div
      data-testid="elicitation-action-card-submitted"
      className="mt-4 flex flex-wrap items-center justify-between gap-3 rounded-lg border border-border/70 bg-muted/30 px-3 py-2.5"
      role="status"
    >
      <div className="flex items-center gap-2 text-sm text-foreground">
        {isDeclined ? (
          <XCircle
            className="h-4 w-4 shrink-0 text-muted-foreground"
            aria-hidden="true"
          />
        ) : (
          <CheckCircle2
            className="h-4 w-4 shrink-0 text-primary"
            aria-hidden="true"
          />
        )}
        <span>{label}</span>
      </div>
      {variant === "standalone" && (
        <Link
          pathname={ROUTES.chat}
          options={{ pathParams: { threadId } }}
          className="text-sm font-medium text-primary underline-offset-4 hover:underline"
        >
          {t(($) => {
            return $.chat.elicitation.openConversation;
          })}
        </Link>
      )}
    </div>
  );
}

function ElicitationFormActions({
  submitting,
  busy,
  threadId,
  variant,
  onDecline,
}: {
  readonly submitting: boolean;
  readonly busy: boolean;
  readonly threadId: string;
  readonly variant: ElicitationActionCardVariant;
  readonly onDecline: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
      <div className="flex flex-wrap items-center gap-2">
        <Button type="submit" size="sm" disabled={busy}>
          {submitting
            ? t(($) => {
                return $.chat.elicitation.submitting;
              })
            : t(($) => {
                return $.chat.elicitation.submit;
              })}
        </Button>
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={busy}
          onClick={onDecline}
        >
          {t(($) => {
            return $.chat.elicitation.decline;
          })}
        </Button>
      </div>
      {variant === "standalone" && (
        <Link
          pathname={ROUTES.chat}
          options={{ pathParams: { threadId } }}
          className="text-xs font-medium text-muted-foreground underline-offset-4 hover:text-foreground hover:underline"
        >
          {t(($) => {
            return $.chat.elicitation.openConversation;
          })}
        </Link>
      )}
    </div>
  );
}

function ElicitationCardContent({
  signals,
  variant,
  receipt,
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant: ElicitationActionCardVariant;
  readonly receipt: "pending" | "submitted";
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const draft = useGet(signals.draft$);
  const numericText = useGet(signals.numericText$);
  const validation = useGet(signals.validation$);
  const showValidation = useGet(signals.showValidation$);
  const submittedOutcome = useGet(signals.submittedOutcome$);
  const setFieldValue = useSet(signals.setFieldValue$);
  const setNumericText = useSet(signals.setNumericText$);
  const toggleMultiOption = useSet(signals.toggleMultiOption$);
  const [submitOp, submit] = useLoadableSet(signals.submit$);
  const [declineOp, decline] = useLoadableSet(signals.decline$);

  const busy = submitOp.state === "loading" || declineOp.state === "loading";
  const failed =
    submitOp.state === "hasError" || declineOp.state === "hasError";
  const isAnswered = submittedOutcome !== null || receipt === "submitted";

  const { payload } = signals;
  const requiredSet = new Set(payload.requestedSchema.required ?? []);
  const fieldErrors =
    showValidation && !validation.valid ? validation.fieldErrors : {};

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!busy && !isAnswered) {
      detach(submit(pageSignal), Reason.DomCallback);
    }
  };

  const handleDecline = () => {
    if (!busy && !isAnswered) {
      detach(decline(pageSignal), Reason.DomCallback);
    }
  };

  const handleFormKeyDown = (event: KeyboardEvent<HTMLFormElement>) => {
    if (event.key === "Enter" && event.nativeEvent.isComposing) {
      event.preventDefault();
    }
  };

  return (
    <div className="space-y-4">
      <ElicitationCardHeader
        source={payload.source}
        title={payload.title}
        message={payload.message}
      />

      {isAnswered ? (
        <ElicitationSubmittedBanner
          outcome={submittedOutcome ?? "already_answered"}
          threadId={signals.threadId}
          variant={variant}
        />
      ) : (
        <form
          onSubmit={handleSubmit}
          onKeyDown={handleFormKeyDown}
          noValidate
          className="space-y-4"
        >
          <div className="space-y-3">
            {Object.entries(payload.requestedSchema.properties).map(
              ([key, field]) => {
                return (
                  <ElicitationFormField
                    key={key}
                    fieldId={`elicitation-${signals.requestId}-${key}`}
                    fieldKey={key}
                    field={field}
                    required={requiredSet.has(key)}
                    value={draft[key]}
                    numericText={numericText[key] ?? ""}
                    error={fieldErrors[key]}
                    disabled={busy}
                    onValueChange={(nextValue) => {
                      setFieldValue(key, nextValue);
                    }}
                    onNumericTextChange={(nextText) => {
                      setNumericText(key, nextText);
                    }}
                    onToggleMultiOption={(optionValue, checked) => {
                      toggleMultiOption(key, optionValue, checked);
                    }}
                  />
                );
              },
            )}
          </div>

          {failed && (
            <div
              className="flex items-center gap-2 text-xs text-destructive"
              role="alert"
            >
              <AlertCircle
                className="h-3.5 w-3.5 shrink-0"
                aria-hidden="true"
              />
              <span>
                {t(($) => {
                  return $.chat.elicitation.submitFailed;
                })}
              </span>
            </div>
          )}

          <ElicitationFormActions
            submitting={submitOp.state === "loading"}
            busy={busy}
            threadId={signals.threadId}
            variant={variant}
            onDecline={handleDecline}
          />
        </form>
      )}
    </div>
  );
}

function ElicitationBooleanField({
  fieldId,
  label,
  description,
  descriptionId,
  error,
  errorId,
  describedBy,
  required,
  checked,
  disabled,
  onCheckedChange,
}: {
  readonly fieldId: string;
  readonly label: string;
  readonly description?: string;
  readonly descriptionId?: string;
  readonly error?: string;
  readonly errorId?: string;
  readonly describedBy?: string;
  readonly required: boolean;
  readonly checked: boolean;
  readonly disabled: boolean;
  readonly onCheckedChange: (checked: boolean) => void;
}) {
  return (
    <div className="space-y-1">
      <label
        htmlFor={fieldId}
        className="flex items-start gap-2.5 text-sm text-foreground"
      >
        <Checkbox
          id={fieldId}
          checked={checked}
          disabled={disabled}
          aria-invalid={error !== undefined || undefined}
          aria-describedby={describedBy}
          className="mt-0.5"
          onCheckedChange={(nextChecked) => {
            onCheckedChange(nextChecked === true);
          }}
        />
        <span className="min-w-0 flex-1 space-y-0.5">
          <span className="block font-medium leading-5">
            {label}
            {required && <span className="ml-0.5 text-destructive">*</span>}
          </span>
          {description && (
            <span
              id={descriptionId}
              className="block text-xs leading-4 text-muted-foreground"
            >
              {description}
            </span>
          )}
        </span>
      </label>
      {error && (
        <p id={errorId} className="text-xs text-destructive" role="alert">
          {error}
        </p>
      )}
    </div>
  );
}

function isGroupedElicitationField(
  field: Exclude<McpElicitationField, { type: "boolean" }>,
): boolean {
  if (field.type === "array") {
    return true;
  }
  if (field.type === "string" && ("enum" in field || "oneOf" in field)) {
    return (
      (mcpElicitationFieldOptions(field)?.length ?? 0) <=
      COMPACT_RADIO_OPTION_LIMIT
    );
  }
  return false;
}

function ElicitationFormField({
  fieldId,
  fieldKey,
  field,
  required,
  value,
  numericText,
  error,
  disabled,
  onValueChange,
  onNumericTextChange,
  onToggleMultiOption,
}: {
  readonly fieldId: string;
  readonly fieldKey: string;
  readonly field: McpElicitationField;
  readonly required: boolean;
  readonly value: McpElicitationContentValue | undefined;
  readonly numericText: string;
  readonly error?: string;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
  readonly onNumericTextChange: (next: string) => void;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  const label = field.title ?? fieldKey;
  const descriptionId = field.description ? `${fieldId}-desc` : undefined;
  const errorId = error ? `${fieldId}-err` : undefined;
  const describedBy =
    [descriptionId, errorId].filter(Boolean).join(" ") || undefined;

  if (field.type === "boolean") {
    return (
      <ElicitationBooleanField
        fieldId={fieldId}
        label={label}
        description={field.description}
        descriptionId={descriptionId}
        error={error}
        errorId={errorId}
        describedBy={describedBy}
        required={required}
        checked={value === true}
        disabled={disabled}
        onCheckedChange={(checked) => {
          onValueChange(checked);
        }}
      />
    );
  }

  const isGroupedControl = isGroupedElicitationField(field);
  const labelId = isGroupedControl ? `${fieldId}-label` : undefined;

  return (
    <div className="space-y-1.5">
      <div className="space-y-0.5">
        {isGroupedControl ? (
          <span
            id={labelId}
            className="block text-sm font-medium leading-5 text-foreground"
          >
            {label}
            {required && <span className="ml-0.5 text-destructive">*</span>}
          </span>
        ) : (
          <label
            htmlFor={fieldId}
            className="block text-sm font-medium leading-5 text-foreground"
          >
            {label}
            {required && <span className="ml-0.5 text-destructive">*</span>}
          </label>
        )}
        {field.description && (
          <p
            id={descriptionId}
            className="text-xs leading-4 text-muted-foreground"
          >
            {field.description}
          </p>
        )}
      </div>

      <ElicitationFieldControl
        fieldId={fieldId}
        labelId={labelId}
        field={field}
        value={value}
        numericText={numericText}
        describedBy={describedBy}
        hasError={error !== undefined}
        disabled={disabled}
        onValueChange={onValueChange}
        onNumericTextChange={onNumericTextChange}
        onToggleMultiOption={onToggleMultiOption}
      />

      {error && (
        <p id={errorId} className="text-xs text-destructive" role="alert">
          {error}
        </p>
      )}
    </div>
  );
}

function ElicitationMultiSelectControl({
  fieldId,
  labelId,
  field,
  value,
  describedBy,
  disabled,
  onToggleMultiOption,
}: {
  readonly fieldId: string;
  readonly labelId?: string;
  readonly field: Extract<McpElicitationField, { type: "array" }>;
  readonly value: McpElicitationContentValue | undefined;
  readonly describedBy?: string;
  readonly disabled: boolean;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  const options = mcpElicitationFieldOptions(field) ?? [];
  const selected = new Set(Array.isArray(value) ? value : []);
  return (
    <div
      id={fieldId}
      role="group"
      aria-labelledby={labelId}
      aria-describedby={describedBy}
      className="space-y-2 pt-0.5"
    >
      {options.map((option, index) => {
        const optionId = `${fieldId}-opt-${index}`;
        return (
          <label
            key={option.value}
            htmlFor={optionId}
            className="flex items-center gap-2.5 text-sm text-foreground"
          >
            <Checkbox
              id={optionId}
              checked={selected.has(option.value)}
              disabled={disabled}
              onCheckedChange={(checked) => {
                onToggleMultiOption(option.value, checked === true);
              }}
            />
            <span className="min-w-0 break-words leading-5">
              {option.label}
            </span>
          </label>
        );
      })}
    </div>
  );
}

function ElicitationSingleSelectControl({
  fieldId,
  labelId,
  field,
  value,
  describedBy,
  hasError,
  disabled,
  onValueChange,
}: {
  readonly fieldId: string;
  readonly labelId?: string;
  readonly field: McpElicitationField;
  readonly value: McpElicitationContentValue | undefined;
  readonly describedBy?: string;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
}) {
  const { t } = useTranslation();
  const options = mcpElicitationFieldOptions(field) ?? [];
  const currentValue = typeof value === "string" ? value : "";
  if (options.length <= COMPACT_RADIO_OPTION_LIMIT) {
    return (
      <RadioGroup
        id={fieldId}
        value={currentValue}
        disabled={disabled}
        aria-labelledby={labelId}
        aria-invalid={hasError || undefined}
        aria-describedby={describedBy}
        className="space-y-2 pt-0.5"
        onValueChange={(nextValue) => {
          if (typeof nextValue === "string") {
            onValueChange(nextValue);
          }
        }}
      >
        {options.map((option, index) => {
          const optionId = `${fieldId}-radio-${index}`;
          return (
            <label
              key={option.value}
              htmlFor={optionId}
              className="flex items-center gap-2.5 text-sm text-foreground"
            >
              <Radio id={optionId} value={option.value} />
              <span className="min-w-0 break-words leading-5">
                {option.label}
              </span>
            </label>
          );
        })}
      </RadioGroup>
    );
  }

  return (
    <Select
      items={options}
      value={typeof value === "string" ? value : null}
      disabled={disabled}
      onValueChange={(nextValue) => {
        onValueChange(nextValue ?? undefined);
      }}
    >
      <SelectTrigger
        id={fieldId}
        aria-invalid={hasError || undefined}
        aria-describedby={describedBy}
      >
        <SelectValue
          placeholder={t(($) => {
            return $.chat.elicitation.selectPlaceholder;
          })}
        />
      </SelectTrigger>
      <SelectContent>
        {options.map((option) => {
          return (
            <SelectItem key={option.value} value={option.value}>
              {option.label}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}

function ElicitationTextInputControl({
  fieldId,
  format,
  value,
  describedBy,
  hasError,
  disabled,
  onValueChange,
}: {
  readonly fieldId: string;
  readonly format?: string;
  readonly value: McpElicitationContentValue | undefined;
  readonly describedBy?: string;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
}) {
  const { t } = useTranslation();
  const inputType =
    format === "email"
      ? "email"
      : format === "uri"
        ? "url"
        : format === "date"
          ? "date"
          : "text";

  return (
    <Input
      id={fieldId}
      type={inputType}
      value={typeof value === "string" ? value : ""}
      disabled={disabled}
      placeholder={
        format === "date-time"
          ? t(($) => {
              return $.chat.elicitation.dateTimePlaceholder;
            })
          : undefined
      }
      aria-invalid={hasError || undefined}
      aria-describedby={describedBy}
      onChange={(event) => {
        onValueChange(event.target.value);
      }}
    />
  );
}

function ElicitationFieldControl({
  fieldId,
  labelId,
  field,
  value,
  numericText,
  describedBy,
  hasError,
  disabled,
  onValueChange,
  onNumericTextChange,
  onToggleMultiOption,
}: {
  readonly fieldId: string;
  readonly labelId?: string;
  readonly field: Exclude<McpElicitationField, { type: "boolean" }>;
  readonly value: McpElicitationContentValue | undefined;
  readonly numericText: string;
  readonly describedBy?: string;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
  readonly onNumericTextChange: (next: string) => void;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  if (field.type === "array") {
    return (
      <ElicitationMultiSelectControl
        fieldId={fieldId}
        labelId={labelId}
        field={field}
        value={value}
        describedBy={describedBy}
        disabled={disabled}
        onToggleMultiOption={onToggleMultiOption}
      />
    );
  }

  if (field.type === "number" || field.type === "integer") {
    return (
      <Input
        id={fieldId}
        type="number"
        inputMode={field.type === "integer" ? "numeric" : "decimal"}
        step={field.type === "integer" ? 1 : "any"}
        min={field.minimum}
        max={field.maximum}
        value={numericText}
        disabled={disabled}
        aria-invalid={hasError || undefined}
        aria-describedby={describedBy}
        onChange={(event) => {
          onNumericTextChange(event.target.value);
        }}
      />
    );
  }

  if ("enum" in field || "oneOf" in field) {
    return (
      <ElicitationSingleSelectControl
        fieldId={fieldId}
        labelId={labelId}
        field={field}
        value={value}
        describedBy={describedBy}
        hasError={hasError}
        disabled={disabled}
        onValueChange={onValueChange}
      />
    );
  }

  return (
    <ElicitationTextInputControl
      fieldId={fieldId}
      format={"format" in field ? field.format : undefined}
      value={value}
      describedBy={describedBy}
      hasError={hasError}
      disabled={disabled}
      onValueChange={onValueChange}
    />
  );
}
