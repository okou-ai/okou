import type {
  PeopleForm,
  PeopleFormAnswerValue,
  PeopleFormField,
} from "@okouai/api-contracts/contracts/people";
import { Badge, Button, Input, Skeleton, cn } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { Check, CheckCircle2, ClipboardList, Plus, X } from "lucide-react";
import type { FormEvent, KeyboardEvent } from "react";
import { useTranslation } from "react-i18next";

import type { PeopleFormSignals } from "../../signals/chat-page/people-form-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "./components/chat-card.tsx";

function resolveFieldValue(
  field: PeopleFormField,
  draft: Readonly<Record<string, PeopleFormAnswerValue>>,
): PeopleFormAnswerValue {
  if (draft[field.key] !== undefined) {
    return draft[field.key];
  }
  if (field.defaultValue !== undefined) {
    return field.defaultValue;
  }
  if (field.type === "multi_select" || field.type === "tags") {
    return [];
  }
  return "";
}

function TagsFieldInput({
  field,
  values,
  inputValue,
  disabled,
  onInputChange,
  onAdd,
  onRemove,
}: {
  readonly field: PeopleFormField;
  readonly values: readonly string[];
  readonly inputValue: string;
  readonly disabled: boolean;
  readonly onInputChange: (value: string) => void;
  readonly onAdd: (tag: string) => void;
  readonly onRemove: (tag: string) => void;
}) {
  const { t } = useTranslation();

  const commit = () => {
    const trimmed = inputValue.trim();
    if (!trimmed) {
      return;
    }
    onAdd(trimmed);
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "Enter") {
      event.preventDefault();
      commit();
    }
  };

  return (
    <div className="space-y-2">
      {values.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {values.map((tag) => {
            return (
              <span
                key={tag}
                className="inline-flex items-center gap-1 rounded-md border border-border/70 bg-muted/50 px-2 py-0.5 text-xs font-medium text-foreground"
              >
                <span>{tag}</span>
                {!disabled && (
                  <button
                    type="button"
                    onClick={() => {
                      onRemove(tag);
                    }}
                    className="rounded-sm p-0.5 text-muted-foreground hover:text-foreground"
                    aria-label={tag}
                  >
                    <X size={12} />
                  </button>
                )}
              </span>
            );
          })}
        </div>
      )}
      <div className="flex items-center gap-1.5">
        <Input
          type="text"
          value={inputValue}
          disabled={disabled}
          onChange={(event) => {
            onInputChange(event.target.value);
          }}
          onKeyDown={handleKeyDown}
          placeholder={
            field.placeholder ??
            t(($) => {
              return $.people.form.addTagPlaceholder;
            })
          }
          className="h-8 text-sm"
        />
        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={disabled || inputValue.trim().length === 0}
          onClick={commit}
        >
          <Plus size={14} />
          {t(($) => {
            return $.people.form.addTag;
          })}
        </Button>
      </div>
    </div>
  );
}

function OptionPillGroup({
  options,
  isSelected,
  disabled,
  onSelect,
}: {
  readonly options: NonNullable<PeopleFormField["options"]>;
  readonly isSelected: (optionValue: string) => boolean;
  readonly disabled: boolean;
  readonly onSelect: (optionValue: string) => void;
}) {
  return (
    <div className="flex flex-wrap gap-1.5">
      {options.map((option) => {
        const active = isSelected(option.value);
        return (
          <button
            key={option.value}
            type="button"
            disabled={disabled}
            onClick={() => {
              onSelect(option.value);
            }}
            className={cn(
              "inline-flex items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-xs font-medium transition-colors",
              active
                ? "border-primary bg-primary/10 text-foreground"
                : "border-border/70 bg-background text-muted-foreground hover:border-border hover:text-foreground",
              disabled && "cursor-not-allowed opacity-60",
            )}
          >
            {active && <Check size={12} className="text-primary" />}
            <span>{option.label}</span>
          </button>
        );
      })}
    </div>
  );
}

function DynamicFormField({
  field,
  value,
  tagInput,
  disabled,
  onChange,
  onTagInputChange,
  onToggleMulti,
  onAddTag,
  onRemoveTag,
}: {
  readonly field: PeopleFormField;
  readonly value: PeopleFormAnswerValue;
  readonly tagInput: string;
  readonly disabled: boolean;
  readonly onChange: (value: PeopleFormAnswerValue) => void;
  readonly onTagInputChange: (value: string) => void;
  readonly onToggleMulti: (optionValue: string) => void;
  readonly onAddTag: (tag: string) => void;
  readonly onRemoveTag: (tag: string) => void;
}) {
  const { t } = useTranslation();

  return (
    <div className="space-y-1.5">
      <div className="flex items-center gap-1.5">
        <label className="text-xs font-medium text-foreground">
          {field.label}
        </label>
        {field.required && (
          <span className="text-[11px] text-muted-foreground">
            {t(($) => {
              return $.people.form.required;
            })}
          </span>
        )}
      </div>
      {field.description && (
        <p className="text-xs text-muted-foreground">{field.description}</p>
      )}

      {field.type === "single_select" && field.options && (
        <OptionPillGroup
          options={field.options}
          isSelected={(optionValue) => {
            return value === optionValue;
          }}
          disabled={disabled}
          onSelect={onChange}
        />
      )}

      {field.type === "multi_select" && field.options && (
        <OptionPillGroup
          options={field.options}
          isSelected={(optionValue) => {
            return Array.isArray(value) && value.includes(optionValue);
          }}
          disabled={disabled}
          onSelect={onToggleMulti}
        />
      )}

      {field.type === "tags" && (
        <TagsFieldInput
          field={field}
          values={Array.isArray(value) ? value : []}
          inputValue={tagInput}
          disabled={disabled}
          onInputChange={onTagInputChange}
          onAdd={onAddTag}
          onRemove={onRemoveTag}
        />
      )}

      {field.type === "text" && (
        <Input
          type="text"
          value={typeof value === "string" ? value : String(value)}
          disabled={disabled}
          placeholder={field.placeholder}
          onChange={(event) => {
            onChange(event.target.value);
          }}
          className="h-8 text-sm"
        />
      )}

      {field.type === "number" && (
        <Input
          type="number"
          value={
            typeof value === "number" || typeof value === "string" ? value : ""
          }
          disabled={disabled}
          placeholder={field.placeholder}
          onChange={(event) => {
            const raw = event.target.value;
            onChange(raw === "" ? "" : Number(raw));
          }}
          className="h-8 max-w-[180px] text-sm tabular-nums"
        />
      )}
    </div>
  );
}

function SubmittedAnswersSummary({ form }: { readonly form: PeopleForm }) {
  const answers = form.answers ?? {};
  return (
    <div className="mt-3 flex flex-wrap gap-1.5">
      {form.fields.map((field) => {
        const value = answers[field.key];
        if (
          value === undefined ||
          (typeof value === "string" && value.trim().length === 0) ||
          (Array.isArray(value) && value.length === 0)
        ) {
          return null;
        }
        const display = Array.isArray(value)
          ? value
              .map((v) => {
                return (
                  field.options?.find((o) => {
                    return o.value === v;
                  })?.label ?? v
                );
              })
              .join(", ")
          : typeof value === "string"
            ? (field.options?.find((o) => {
                return o.value === value;
              })?.label ?? value)
            : String(value);
        return (
          <span
            key={field.key}
            className="inline-flex items-center gap-1 rounded-md border border-border/60 bg-muted/40 px-2 py-0.5 text-xs text-muted-foreground"
          >
            <span className="font-medium text-foreground">{field.label}:</span>
            <span className="truncate max-w-[240px]">{display}</span>
          </span>
        );
      })}
    </div>
  );
}

function PeopleFormHeader({ form }: { readonly form: PeopleForm }) {
  const { t } = useTranslation();
  return (
    <div className="flex items-start justify-between gap-2">
      <div className="flex min-w-0 items-center gap-2">
        <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-foreground">
          <ClipboardList size={16} />
        </div>
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-2">
            <h4 className="truncate text-sm font-medium text-foreground">
              {form.title}
            </h4>
            <Badge className="text-[11px]">
              {form.skillSlug ??
                t(($) => {
                  return $.people.form.badge;
                })}
            </Badge>
          </div>
          {form.description && (
            <p className="mt-0.5 text-xs text-muted-foreground">
              {form.description}
            </p>
          )}
        </div>
      </div>
      {form.status === "submitted" && (
        <Badge className="shrink-0 gap-1 text-emerald-700 dark:text-emerald-400">
          <CheckCircle2 size={12} />
          {t(($) => {
            return $.people.form.submitted;
          })}
        </Badge>
      )}
      {form.status === "dismissed" && (
        <Badge className="shrink-0 text-muted-foreground">
          {t(($) => {
            return $.people.form.dismissed;
          })}
        </Badge>
      )}
    </div>
  );
}

function PendingPeopleForm({
  form,
  signals,
}: {
  readonly form: PeopleForm;
  readonly signals: PeopleFormSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const draft = useGet(signals.draft$);
  const tagInputs = useGet(signals.tagInputs$);
  const submitting = useGet(signals.submitting$);
  const error = useGet(signals.error$);
  const setFieldValue = useSet(signals.setFieldValue$);
  const setTagInput = useSet(signals.setTagInput$);
  const toggleMultiOption = useSet(signals.toggleMultiOption$);
  const addTag = useSet(signals.addTag$);
  const removeTag = useSet(signals.removeTag$);
  const submit = useSet(signals.submit$);
  const dismiss = useSet(signals.dismiss$);

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    detach(
      submit(pageSignal),
      Reason.DomCallback,
      "submit people criteria form",
    );
  };

  const handleDismiss = () => {
    detach(
      dismiss(pageSignal),
      Reason.DomCallback,
      "dismiss people criteria form",
    );
  };

  return (
    <form onSubmit={handleSubmit} className="mt-4 space-y-3.5">
      {form.fields.map((field) => {
        return (
          <DynamicFormField
            key={field.key}
            field={field}
            value={resolveFieldValue(field, draft)}
            tagInput={tagInputs[field.key] ?? ""}
            disabled={submitting}
            onChange={(value) => {
              setFieldValue(field.key, value);
            }}
            onTagInputChange={(value) => {
              setTagInput(field.key, value);
            }}
            onToggleMulti={(optionValue) => {
              toggleMultiOption(field.key, optionValue);
            }}
            onAddTag={(tag) => {
              addTag(field.key, tag);
            }}
            onRemoveTag={(tag) => {
              removeTag(field.key, tag);
            }}
          />
        );
      })}

      {error && (
        <p className="text-xs text-destructive" role="alert">
          {error}
        </p>
      )}

      <div className="flex items-center justify-end gap-2 pt-1">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={submitting}
          onClick={handleDismiss}
        >
          {t(($) => {
            return $.people.form.dismiss;
          })}
        </Button>
        <Button type="submit" size="sm" disabled={submitting}>
          {submitting
            ? t(($) => {
                return $.people.form.submitting;
              })
            : (form.submitLabel ??
              t(($) => {
                return $.people.form.submitDefault;
              }))}
        </Button>
      </div>
    </form>
  );
}

export function PeopleFormCard({
  signals,
  variant = "inline",
}: {
  readonly signals: PeopleFormSignals;
  readonly variant?: "inline" | "standalone";
}) {
  const { t } = useTranslation();
  const formLoadable = useLastLoadable(signals.form$);
  const form = formLoadable.state === "hasData" ? formLoadable.data : undefined;

  return (
    <div
      className={
        variant === "standalone"
          ? "@container w-full max-w-2xl"
          : "@container w-full max-w-xl"
      }
    >
      <ChatCard
        data-testid="people-form-card"
        className={cn(
          "w-full text-left",
          variant === "standalone" ? "p-5 sm:p-6" : "p-4",
        )}
      >
        {formLoadable.state === "loading" && !form ? (
          <div className="space-y-3">
            <Skeleton className="h-5 w-48 rounded-md" />
            <Skeleton className="h-4 w-72 rounded-md" />
            <div className="flex gap-2">
              <Skeleton className="h-8 w-24 rounded-lg" />
              <Skeleton className="h-8 w-28 rounded-lg" />
            </div>
          </div>
        ) : !form ? (
          <div className="text-sm text-muted-foreground">
            {t(($) => {
              return $.people.form.unavailable;
            })}
          </div>
        ) : (
          <div>
            <PeopleFormHeader form={form} />
            {form.status === "submitted" ? (
              <SubmittedAnswersSummary form={form} />
            ) : form.status === "dismissed" ? null : (
              <PendingPeopleForm form={form} signals={signals} />
            )}
          </div>
        )}
      </ChatCard>
    </div>
  );
}
