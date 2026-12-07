import {
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  type McpElicitationContentValue,
  type McpElicitationField,
  type McpElicitationFieldIssue,
  type McpElicitationStringFormat,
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
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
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

type ElicitationReceiptViewState =
  "loading" | "error" | "pending" | "submitted";

function resolveReceiptViewState(
  receiptLoadable: ReturnType<typeof useLoadable<"pending" | "submitted">>,
  lastReceipt: ReturnType<typeof useLastLoadable<"pending" | "submitted">>,
): ElicitationReceiptViewState {
  if (receiptLoadable.state === "hasData") {
    return receiptLoadable.data;
  }
  if (lastReceipt.state === "hasData") {
    return lastReceipt.data;
  }
  return receiptLoadable.state === "hasError" ? "error" : "loading";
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
  const receiptState = resolveReceiptViewState(receiptLoadable, lastReceipt);

  return (
    <ElicitationCardContent
      signals={signals}
      variant={variant}
      receiptState={receiptState}
    />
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

function ElicitationSubmittedFooter({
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
      className="flex min-h-8 flex-wrap items-center justify-between gap-2 pt-1"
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
  alertKind,
  threadId,
  variant,
  onDecline,
}: {
  readonly submitting: boolean;
  readonly busy: boolean;
  readonly alertKind: "load" | "submit" | null;
  readonly threadId: string;
  readonly variant: ElicitationActionCardVariant;
  readonly onDecline: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex min-h-8 flex-wrap items-center justify-between gap-2 pt-1">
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
        {alertKind !== null && <ElicitationFormAlert kind={alertKind} />}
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

function ElicitationFormatErrorText({
  format,
}: {
  readonly format: McpElicitationStringFormat;
}) {
  const { t } = useTranslation();
  switch (format) {
    case "email": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidEmail;
      });
    }
    case "uri": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidUrl;
      });
    }
    case "date": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidDate;
      });
    }
    case "date-time": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidDateTime;
      });
    }
  }
}

function ElicitationFieldErrorText({
  issue,
}: {
  readonly issue: McpElicitationFieldIssue;
}) {
  const { t } = useTranslation();
  switch (issue.code) {
    case "required": {
      return t(($) => {
        return $.chat.elicitation.validation.required;
      });
    }
    case "invalid_number": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidNumber;
      });
    }
    case "invalid_integer": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidInteger;
      });
    }
    case "number_too_small": {
      return t(
        ($) => {
          return $.chat.elicitation.validation.minNumber;
        },
        { min: issue.minimum },
      );
    }
    case "number_too_large": {
      return t(
        ($) => {
          return $.chat.elicitation.validation.maxNumber;
        },
        { max: issue.maximum },
      );
    }
    case "string_too_short": {
      return t(
        ($) => {
          return $.chat.elicitation.validation.minLength;
        },
        { min: issue.minLength },
      );
    }
    case "string_too_long": {
      return t(
        ($) => {
          return $.chat.elicitation.validation.maxLength;
        },
        { max: issue.maxLength },
      );
    }
    case "invalid_format": {
      return <ElicitationFormatErrorText format={issue.format} />;
    }
    case "invalid_option": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidOption;
      });
    }
    case "too_few_options": {
      return t(
        ($) => {
          return $.chat.elicitation.validation.minItems;
        },
        { min: issue.minItems },
      );
    }
    case "select_at_least_one": {
      return t(($) => {
        return $.chat.elicitation.validation.selectAtLeastOne;
      });
    }
    case "too_many_options": {
      return t(
        ($) => {
          return $.chat.elicitation.validation.maxItems;
        },
        { max: issue.maxItems },
      );
    }
    case "invalid_boolean":
    case "invalid_text":
    case "invalid_option_list":
    case "duplicate_options": {
      return t(($) => {
        return $.chat.elicitation.validation.invalidValue;
      });
    }
  }
}

function ElicitationFieldError({
  issue,
}: {
  readonly issue: McpElicitationFieldIssue;
}) {
  return (
    <p className="text-xs text-destructive" role="alert">
      <ElicitationFieldErrorText issue={issue} />
    </p>
  );
}

function ElicitationFormAlert({ kind }: { readonly kind: "load" | "submit" }) {
  const { t } = useTranslation();
  return (
    <span
      data-testid={
        kind === "load" ? "elicitation-action-card-error" : undefined
      }
      className="inline-flex items-center gap-1.5 text-xs text-destructive"
      role="alert"
    >
      <AlertCircle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
      <span>
        {kind === "load"
          ? t(($) => {
              return $.chat.elicitation.loadFailed;
            })
          : t(($) => {
              return $.chat.elicitation.submitFailed;
            })}
      </span>
    </span>
  );
}

function mutationFailed(mutation: {
  readonly state: string;
  readonly error?: unknown;
}): boolean {
  return mutation.state === "hasError" && !isAbortError(mutation.error);
}

function ElicitationCardContent({
  signals,
  variant,
  receiptState,
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant: ElicitationActionCardVariant;
  readonly receiptState: ElicitationReceiptViewState;
}) {
  const pageSignal = useGet(pageSignal$);
  const answeredInTranscript = useGet(signals.answeredInTranscript$);
  const draft = useGet(signals.draft$);
  const numericText = useGet(signals.numericText$);
  const validation = useGet(signals.validation$);
  const showValidation = useGet(signals.showValidation$);
  const inFlightAction = useGet(signals.inFlightAction$);
  const submittedOutcome = useGet(signals.submittedOutcome$);
  const setFieldValue = useSet(signals.setFieldValue$);
  const setNumericText = useSet(signals.setNumericText$);
  const toggleMultiOption = useSet(signals.toggleMultiOption$);
  const [submitOp, submit] = useLoadableSet(signals.submit$);
  const [declineOp, decline] = useLoadableSet(signals.decline$);

  const submitting =
    inFlightAction === "accept" || submitOp.state === "loading";
  const busy =
    inFlightAction !== null ||
    submitOp.state === "loading" ||
    declineOp.state === "loading";
  const isAnswered =
    submittedOutcome !== null ||
    answeredInTranscript ||
    receiptState === "submitted";
  const controlsDisabled = busy || isAnswered || receiptState === "loading";
  const failed = mutationFailed(submitOp) || mutationFailed(declineOp);
  const alertKind = failed
    ? "submit"
    : receiptState === "error"
      ? "load"
      : null;

  const { payload } = signals;
  const propertyEntries = Object.entries(payload.requestedSchema.properties);
  const requiredSet = new Set(payload.requestedSchema.required ?? []);
  const fieldIssues: Readonly<Record<string, McpElicitationFieldIssue>> =
    !isAnswered && showValidation && !validation.valid
      ? validation.fieldIssues
      : {};

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!controlsDisabled) {
      detach(submit(pageSignal), Reason.DomCallback);
    }
  };

  const handleDecline = () => {
    if (!controlsDisabled) {
      detach(decline(pageSignal), Reason.DomCallback);
    }
  };

  const handleFormKeyDown = (event: KeyboardEvent<HTMLFormElement>) => {
    if (
      event.key === "Enter" &&
      (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)
    ) {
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

      <form
        onSubmit={handleSubmit}
        onKeyDown={handleFormKeyDown}
        noValidate
        className="space-y-4"
      >
        {propertyEntries.length > 0 && (
          <div className="space-y-3">
            {propertyEntries.map(([key, field]) => {
              return (
                <ElicitationFormField
                  key={key}
                  fieldKey={key}
                  field={field}
                  required={requiredSet.has(key)}
                  value={draft[key]}
                  numericText={numericText[key] ?? ""}
                  issue={fieldIssues[key]}
                  disabled={controlsDisabled}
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
            })}
          </div>
        )}

        {isAnswered ? (
          <ElicitationSubmittedFooter
            outcome={submittedOutcome ?? "already_answered"}
            threadId={signals.threadId}
            variant={variant}
          />
        ) : (
          <ElicitationFormActions
            submitting={submitting}
            busy={controlsDisabled}
            alertKind={alertKind}
            threadId={signals.threadId}
            variant={variant}
            onDecline={handleDecline}
          />
        )}
      </form>
    </div>
  );
}

function ElicitationBooleanField({
  label,
  description,
  issue,
  required,
  checked,
  disabled,
  onCheckedChange,
}: {
  readonly label: string;
  readonly description?: string;
  readonly issue?: McpElicitationFieldIssue;
  readonly required: boolean;
  readonly checked: boolean;
  readonly disabled: boolean;
  readonly onCheckedChange: (checked: boolean) => void;
}) {
  return (
    <div className="space-y-1">
      <label className="flex items-start gap-2.5 text-sm text-foreground">
        <Checkbox
          checked={checked}
          disabled={disabled}
          aria-label={label}
          aria-description={description}
          aria-invalid={issue !== undefined || undefined}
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
            <span className="block text-xs leading-4 text-muted-foreground">
              {description}
            </span>
          )}
        </span>
      </label>
      {issue && <ElicitationFieldError issue={issue} />}
    </div>
  );
}

function isChoiceElicitationField(
  field: Exclude<McpElicitationField, { type: "boolean" }>,
): boolean {
  return field.type === "array" || isSingleSelectEnumField(field);
}

function ElicitationFormField({
  fieldKey,
  field,
  required,
  value,
  numericText,
  issue,
  disabled,
  onValueChange,
  onNumericTextChange,
  onToggleMultiOption,
}: {
  readonly fieldKey: string;
  readonly field: McpElicitationField;
  readonly required: boolean;
  readonly value: McpElicitationContentValue | undefined;
  readonly numericText: string;
  readonly issue?: McpElicitationFieldIssue;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
  readonly onNumericTextChange: (next: string) => void;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  const label = field.title ?? fieldKey;

  if (field.type === "boolean") {
    return (
      <ElicitationBooleanField
        label={label}
        description={field.description}
        issue={issue}
        required={required}
        checked={value === true}
        disabled={disabled}
        onCheckedChange={(checked) => {
          onValueChange(checked);
        }}
      />
    );
  }

  const header = (
    <span className="block space-y-0.5">
      <span className="block text-sm font-medium leading-5 text-foreground">
        {label}
        {required && <span className="ml-0.5 text-destructive">*</span>}
      </span>
      {field.description && (
        <span className="block text-xs leading-4 text-muted-foreground">
          {field.description}
        </span>
      )}
    </span>
  );

  const control = (
    <ElicitationFieldControl
      label={label}
      description={field.description}
      field={field}
      value={value}
      numericText={numericText}
      hasError={issue !== undefined}
      disabled={disabled}
      onValueChange={onValueChange}
      onNumericTextChange={onNumericTextChange}
      onToggleMultiOption={onToggleMultiOption}
    />
  );

  return (
    <div className="space-y-1.5">
      {isChoiceElicitationField(field) ? (
        <>
          {header}
          {control}
        </>
      ) : (
        <label className="block space-y-1.5">
          {header}
          {control}
        </label>
      )}

      {issue && <ElicitationFieldError issue={issue} />}
    </div>
  );
}

function ElicitationMultiSelectControl({
  label,
  description,
  field,
  value,
  disabled,
  onToggleMultiOption,
}: {
  readonly label: string;
  readonly description?: string;
  readonly field: Extract<McpElicitationField, { type: "array" }>;
  readonly value: McpElicitationContentValue | undefined;
  readonly disabled: boolean;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  const options = mcpElicitationFieldOptions(field) ?? [];
  const selected = new Set(Array.isArray(value) ? value : []);
  return (
    <div
      role="group"
      aria-label={label}
      aria-description={description}
      className="space-y-2 pt-0.5"
    >
      {options.map((option) => {
        return (
          <label
            key={option.value}
            className="flex items-center gap-2.5 text-sm text-foreground"
          >
            <Checkbox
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
  label,
  description,
  field,
  value,
  hasError,
  disabled,
  onValueChange,
}: {
  readonly label: string;
  readonly description?: string;
  readonly field: McpElicitationField;
  readonly value: McpElicitationContentValue | undefined;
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
        value={currentValue}
        disabled={disabled}
        aria-label={label}
        aria-description={description}
        aria-invalid={hasError || undefined}
        className="space-y-2 pt-0.5"
        onValueChange={(nextValue) => {
          if (typeof nextValue === "string") {
            onValueChange(nextValue);
          }
        }}
      >
        {options.map((option) => {
          return (
            <label
              key={option.value}
              className="flex items-center gap-2.5 text-sm text-foreground"
            >
              <Radio value={option.value} />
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
        aria-label={label}
        aria-description={description}
        aria-invalid={hasError || undefined}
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
  label,
  description,
  format,
  value,
  hasError,
  disabled,
  onValueChange,
}: {
  readonly label: string;
  readonly description?: string;
  readonly format?: string;
  readonly value: McpElicitationContentValue | undefined;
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
      aria-label={label}
      aria-description={description}
      aria-invalid={hasError || undefined}
      onChange={(event) => {
        onValueChange(event.target.value);
      }}
    />
  );
}

function ElicitationFieldControl({
  label,
  description,
  field,
  value,
  numericText,
  hasError,
  disabled,
  onValueChange,
  onNumericTextChange,
  onToggleMultiOption,
}: {
  readonly label: string;
  readonly description?: string;
  readonly field: Exclude<McpElicitationField, { type: "boolean" }>;
  readonly value: McpElicitationContentValue | undefined;
  readonly numericText: string;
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
        label={label}
        description={description}
        field={field}
        value={value}
        disabled={disabled}
        onToggleMultiOption={onToggleMultiOption}
      />
    );
  }

  if (field.type === "number" || field.type === "integer") {
    return (
      <Input
        type="number"
        inputMode={field.type === "integer" ? "numeric" : "decimal"}
        step={field.type === "integer" ? 1 : "any"}
        min={field.minimum}
        max={field.maximum}
        value={numericText}
        disabled={disabled}
        aria-label={label}
        aria-description={description}
        aria-invalid={hasError || undefined}
        onChange={(event) => {
          onNumericTextChange(event.target.value);
        }}
      />
    );
  }

  if (isSingleSelectEnumField(field)) {
    return (
      <ElicitationSingleSelectControl
        label={label}
        description={description}
        field={field}
        value={value}
        hasError={hasError}
        disabled={disabled}
        onValueChange={onValueChange}
      />
    );
  }

  return (
    <ElicitationTextInputControl
      label={label}
      description={description}
      format={"format" in field ? field.format : undefined}
      value={value}
      hasError={hasError}
      disabled={disabled}
      onValueChange={onValueChange}
    />
  );
}
