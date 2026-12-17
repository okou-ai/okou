import type {
  PeopleForm,
  PeopleFormField,
  PeopleFormValue,
  PeopleFormValues,
} from "@okouai/api-contracts/contracts/campaign";
import {
  Badge,
  Button,
  Input,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
  ToggleButton,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { CheckCircle2, ClipboardList, Plus, X } from "lucide-react";
import { useTranslation } from "react-i18next";

import { peopleCampaignEnabled$ } from "../../signals/campaigns/people-campaign-enabled.ts";
import type { PeopleFormCardSignals } from "../../signals/chat-page/campaign-card-blocks.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "../okou-page/components/chat-card.tsx";

const CUSTOM_SELECT_VALUE = "__custom__";

function resolveFieldValues(
  form: PeopleForm,
  overrides: Readonly<Record<string, PeopleFormValue>>,
): Record<string, PeopleFormValue> {
  const resolved: Record<string, PeopleFormValue> = {};
  for (const field of form.fields) {
    if (overrides[field.key] !== undefined) {
      resolved[field.key] = overrides[field.key];
      continue;
    }
    const existing = form.values?.[field.key] ?? field.defaultValue;
    if (existing !== undefined) {
      resolved[field.key] = existing;
    } else if (field.type === "multi_select" || field.type === "tags") {
      resolved[field.key] = [];
    } else {
      resolved[field.key] = "";
    }
  }
  return resolved;
}

function formatConfirmedValue(
  field: PeopleFormField,
  value: PeopleFormValue | undefined,
): string {
  if (value === undefined) {
    return "—";
  }
  const optionMap = new Map(
    (field.options ?? []).map((opt) => {
      return [opt.value, opt.label];
    }),
  );
  if (Array.isArray(value)) {
    if (value.length === 0) {
      return "—";
    }
    return value
      .map((item) => {
        return optionMap.get(item) ?? item;
      })
      .join(", ");
  }
  const str = String(value);
  return optionMap.get(str) ?? (str.length > 0 ? str : "—");
}

function isFieldValueMissing(
  field: PeopleFormField,
  value: PeopleFormValue | undefined,
): boolean {
  if (!field.required) {
    return false;
  }
  if (value === undefined) {
    return true;
  }
  if (Array.isArray(value)) {
    return value.length === 0;
  }
  if (typeof value === "number") {
    return !Number.isFinite(value);
  }
  return value.trim().length === 0;
}

interface FieldInputProps {
  readonly field: PeopleFormField;
  readonly value: PeopleFormValue | undefined;
  readonly customDraft: string;
  readonly onCustomDraftChange: (next: string) => void;
  readonly onChange: (next: PeopleFormValue) => void;
  readonly disabled: boolean;
}

function SingleSelectFieldInput({
  field,
  value,
  customDraft,
  onCustomDraftChange,
  onChange,
  disabled,
}: FieldInputProps) {
  const { t } = useTranslation();
  const options = field.options ?? [];
  const strVal = typeof value === "string" ? value : "";
  const matchedOption = options.find((opt) => {
    return opt.value === strVal;
  });
  const isUsingCustom =
    field.allowCustom === true && strVal.length > 0 && !matchedOption;
  const selectVal = isUsingCustom ? CUSTOM_SELECT_VALUE : strVal;

  return (
    <div className="flex flex-col gap-2">
      <Select
        value={selectVal}
        disabled={disabled}
        onValueChange={(next) => {
          if (!next) {
            return;
          }
          const nextStr = String(next);
          onChange(nextStr === CUSTOM_SELECT_VALUE ? customDraft : nextStr);
        }}
      >
        <SelectTrigger aria-label={field.label}>
          <SelectValue>
            {matchedOption
              ? matchedOption.label
              : isUsingCustom
                ? strVal
                : (field.placeholder ??
                  t(($) => {
                    return $.campaigns.form.selectPlaceholder;
                  }))}
          </SelectValue>
        </SelectTrigger>
        <SelectContent>
          {options.map((opt) => {
            return (
              <SelectItem key={opt.value} value={opt.value}>
                <span className="flex flex-col">
                  <span>{opt.label}</span>
                  {opt.description && (
                    <span className="text-xs text-muted-foreground">
                      {opt.description}
                    </span>
                  )}
                </span>
              </SelectItem>
            );
          })}
          {field.allowCustom && (
            <SelectItem value={CUSTOM_SELECT_VALUE}>
              {t(($) => {
                return $.campaigns.form.customOption;
              })}
            </SelectItem>
          )}
        </SelectContent>
      </Select>
      {field.allowCustom &&
        (isUsingCustom || selectVal === CUSTOM_SELECT_VALUE) && (
          <Input
            value={isUsingCustom ? strVal : customDraft}
            disabled={disabled}
            placeholder={
              field.placeholder ??
              t(($) => {
                return $.campaigns.form.customPlaceholder;
              })
            }
            onChange={(event) => {
              onCustomDraftChange(event.target.value);
              onChange(event.target.value);
            }}
          />
        )}
    </div>
  );
}

function MultiSelectFieldInput({
  field,
  value,
  customDraft,
  onCustomDraftChange,
  onChange,
  disabled,
}: FieldInputProps) {
  const { t } = useTranslation();
  const options = field.options ?? [];
  const selectedList = Array.isArray(value) ? value : [];
  const optionValues = new Set(
    options.map((opt) => {
      return opt.value;
    }),
  );
  const customSelected = selectedList.filter((item) => {
    return !optionValues.has(item);
  });

  const toggleItem = (item: string) => {
    const exists = selectedList.includes(item);
    onChange(
      exists
        ? selectedList.filter((entry) => {
            return entry !== item;
          })
        : [...selectedList, item],
    );
  };

  const addCustom = () => {
    const trimmed = customDraft.trim();
    if (!trimmed) {
      return;
    }
    if (!selectedList.includes(trimmed)) {
      onChange([...selectedList, trimmed]);
    }
    onCustomDraftChange("");
  };

  return (
    <div className="flex flex-col gap-2">
      <div className="flex flex-wrap gap-1.5">
        {options.map((opt) => {
          return (
            <ToggleButton
              key={opt.value}
              type="button"
              disabled={disabled}
              selected={selectedList.includes(opt.value)}
              onClick={() => {
                toggleItem(opt.value);
              }}
            >
              {opt.label}
            </ToggleButton>
          );
        })}
        {customSelected.map((item) => {
          return (
            <Badge key={item} className="gap-1 text-xs">
              <span>{item}</span>
              <Button
                type="button"
                variant="quiet"
                size="icon-xs"
                disabled={disabled}
                aria-label={t(
                  ($) => {
                    return $.campaigns.form.removeValue;
                  },
                  { value: item },
                )}
                onClick={() => {
                  toggleItem(item);
                }}
              >
                <X className="size-3" />
              </Button>
            </Badge>
          );
        })}
      </div>
      {field.allowCustom && (
        <div className="flex items-center gap-1.5">
          <Input
            value={customDraft}
            disabled={disabled}
            placeholder={
              field.placeholder ??
              t(($) => {
                return $.campaigns.form.customPlaceholder;
              })
            }
            onChange={(event) => {
              onCustomDraftChange(event.target.value);
            }}
            onKeyDown={(event) => {
              if (event.key === "Enter") {
                event.preventDefault();
                addCustom();
              }
            }}
          />
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={disabled}
            onClick={addCustom}
          >
            <Plus className="size-3.5" />
            {t(($) => {
              return $.campaigns.form.addCustom;
            })}
          </Button>
        </div>
      )}
    </div>
  );
}

function TagsFieldInput({
  field,
  value,
  customDraft,
  onCustomDraftChange,
  onChange,
  disabled,
}: FieldInputProps) {
  const { t } = useTranslation();
  const options = field.options ?? [];
  const selectedList = Array.isArray(value) ? value : [];

  const toggleItem = (item: string) => {
    const exists = selectedList.includes(item);
    onChange(
      exists
        ? selectedList.filter((entry) => {
            return entry !== item;
          })
        : [...selectedList, item],
    );
  };

  const addTag = () => {
    const trimmed = customDraft.trim();
    if (!trimmed) {
      return;
    }
    if (!selectedList.includes(trimmed)) {
      onChange([...selectedList, trimmed]);
    }
    onCustomDraftChange("");
  };

  return (
    <div className="flex flex-col gap-2">
      {selectedList.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {selectedList.map((tag) => {
            return (
              <Badge key={tag} className="gap-1 text-xs">
                <span>{tag}</span>
                <Button
                  type="button"
                  variant="quiet"
                  size="icon-xs"
                  disabled={disabled}
                  aria-label={t(
                    ($) => {
                      return $.campaigns.form.removeValue;
                    },
                    { value: tag },
                  )}
                  onClick={() => {
                    toggleItem(tag);
                  }}
                >
                  <X className="size-3" />
                </Button>
              </Badge>
            );
          })}
        </div>
      )}
      {options.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {options
            .filter((opt) => {
              return !selectedList.includes(opt.value);
            })
            .map((opt) => {
              return (
                <Button
                  key={opt.value}
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={disabled}
                  onClick={() => {
                    toggleItem(opt.value);
                  }}
                >
                  <Plus className="size-3" />
                  {opt.label}
                </Button>
              );
            })}
        </div>
      )}
      <div className="flex items-center gap-1.5">
        <Input
          id={`people-form-${field.key}`}
          value={customDraft}
          disabled={disabled}
          placeholder={
            field.placeholder ??
            t(($) => {
              return $.campaigns.form.tagsPlaceholder;
            })
          }
          onChange={(event) => {
            onCustomDraftChange(event.target.value);
          }}
          onKeyDown={(event) => {
            if (event.key === "Enter" || event.key === ",") {
              event.preventDefault();
              addTag();
            }
          }}
        />
        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={disabled}
          onClick={addTag}
        >
          <Plus className="size-3.5" />
          {t(($) => {
            return $.campaigns.form.addTag;
          })}
        </Button>
      </div>
    </div>
  );
}

function PeopleFormFieldInput(props: FieldInputProps) {
  const { field, value, onChange, disabled } = props;
  if (field.type === "text") {
    return (
      <Input
        id={`people-form-${field.key}`}
        value={typeof value === "string" ? value : ""}
        disabled={disabled}
        placeholder={field.placeholder}
        onChange={(event) => {
          onChange(event.target.value);
        }}
      />
    );
  }
  if (field.type === "number") {
    const numberStr =
      typeof value === "number"
        ? String(value)
        : typeof value === "string"
          ? value
          : "";
    return (
      <Input
        id={`people-form-${field.key}`}
        type="number"
        value={numberStr}
        disabled={disabled}
        placeholder={field.placeholder}
        onChange={(event) => {
          const raw = event.target.value;
          if (raw === "") {
            onChange("");
            return;
          }
          const num = Number(raw);
          onChange(Number.isFinite(num) ? num : raw);
        }}
      />
    );
  }
  if (field.type === "single_select") {
    return <SingleSelectFieldInput {...props} />;
  }
  if (field.type === "multi_select") {
    return <MultiSelectFieldInput {...props} />;
  }
  return <TagsFieldInput {...props} />;
}

function PeopleFormConfirmedSummary({ form }: { readonly form: PeopleForm }) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-3">
      <div className="flex items-center justify-between gap-2">
        <div className="flex items-center gap-2 font-medium text-foreground">
          <CheckCircle2 className="size-4 shrink-0 text-brand-text" />
          <span>{form.title}</span>
        </div>
        <Badge className="border-primary/40 bg-brand-subtle text-xs text-brand-text">
          {t(($) => {
            return $.campaigns.form.confirmed;
          })}
        </Badge>
      </div>
      <dl className="grid grid-cols-1 gap-2 rounded-lg border border-border bg-muted/20 p-3 sm:grid-cols-2">
        {form.fields.map((field) => {
          return (
            <div key={field.key} className="flex flex-col gap-0.5">
              <dt className="text-xs text-muted-foreground">{field.label}</dt>
              <dd className="text-sm font-medium text-foreground">
                {formatConfirmedValue(field, form.values?.[field.key])}
              </dd>
            </div>
          );
        })}
      </dl>
    </div>
  );
}

function PeopleFormBody({
  form,
  signals,
  submitting,
  onConfirm,
}: {
  readonly form: PeopleForm;
  readonly signals: PeopleFormCardSignals;
  readonly submitting: boolean;
  readonly onConfirm: (values: PeopleFormValues) => void;
}) {
  const { t } = useTranslation();
  const overrides = useGet(signals.draftOverrides$);
  const customDrafts = useGet(signals.customDrafts$);
  const validationError = useGet(signals.validationError$);
  const setFieldValue = useSet(signals.setFieldValue$);
  const setCustomDraft = useSet(signals.setCustomDraft$);
  const setValidationError = useSet(signals.setValidationError$);

  if (form.isConfirmed) {
    return <PeopleFormConfirmedSummary form={form} />;
  }

  const values = resolveFieldValues(form, overrides);

  const handleSubmit = () => {
    const missing = form.fields.find((field) => {
      return isFieldValueMissing(field, values[field.key]);
    });
    if (missing) {
      setValidationError(
        t(
          ($) => {
            return $.campaigns.form.requiredFieldError;
          },
          { label: missing.label },
        ),
      );
      return;
    }
    setValidationError(null);
    const cleaned: PeopleFormValues = {};
    for (const field of form.fields) {
      const val = values[field.key];
      if (val !== undefined) {
        cleaned[field.key] = val;
      }
    }
    onConfirm(cleaned);
  };

  return (
    <div className="flex flex-col gap-4">
      <div className="flex items-center gap-2 font-medium text-foreground">
        <ClipboardList className="size-4 shrink-0 text-brand-text" />
        <span>{form.title}</span>
      </div>
      <div className="flex flex-col gap-3">
        {form.fields.map((field) => {
          return (
            <div key={field.key} className="flex flex-col gap-1.5">
              <label
                htmlFor={`people-form-${field.key}`}
                className="text-xs font-medium text-foreground"
              >
                {field.label}
                {field.required && (
                  <span className="ml-0.5 text-destructive">*</span>
                )}
              </label>
              <PeopleFormFieldInput
                field={field}
                value={values[field.key]}
                customDraft={customDrafts[field.key] ?? ""}
                onCustomDraftChange={(next) => {
                  setCustomDraft(field.key, next);
                }}
                disabled={submitting}
                onChange={(next) => {
                  setFieldValue(field.key, next);
                }}
              />
            </div>
          );
        })}
      </div>
      {validationError && (
        <p className="text-xs text-destructive">{validationError}</p>
      )}
      <div className="flex justify-end">
        <Button type="button" disabled={submitting} onClick={handleSubmit}>
          {submitting
            ? t(($) => {
                return $.campaigns.form.confirming;
              })
            : (form.confirmLabel ??
              t(($) => {
                return $.campaigns.form.confirm;
              }))}
        </Button>
      </div>
    </div>
  );
}

export function PeopleFormCard({
  signals,
}: {
  readonly signals: PeopleFormCardSignals;
}) {
  const { t } = useTranslation();
  const enabled = useLastResolved(peopleCampaignEnabled$);
  const loadable = useLastLoadable(signals.form$);
  const [confirmLoadable, confirm] = useLoadableSet(signals.confirm$);
  const pageSignal = useGet(pageSignal$);

  if (enabled === false) {
    return (
      <a
        href={signals.href}
        className="text-link hover:text-link-hover hover:underline"
      >
        {signals.originalUrl}
      </a>
    );
  }

  if (enabled === undefined || loadable.state === "loading") {
    return (
      <ChatCard
        data-testid="people-form-card-loading"
        className="w-full max-w-xl p-4"
      >
        <div className="flex flex-col gap-3">
          <Skeleton className="h-5 w-1/2 rounded" />
          <Skeleton className="h-9 w-full rounded" />
          <Skeleton className="h-9 w-full rounded" />
        </div>
      </ChatCard>
    );
  }

  if (loadable.state === "hasError" || loadable.data === null) {
    return (
      <ChatCard
        data-testid="people-form-card-unavailable"
        className="w-full max-w-xl p-4 text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.campaigns.form.unavailable;
        })}
      </ChatCard>
    );
  }

  const form = loadable.data;

  return (
    <ChatCard data-testid="people-form-card" className="w-full max-w-xl p-4">
      <PeopleFormBody
        form={form}
        signals={signals}
        submitting={confirmLoadable?.state === "loading"}
        onConfirm={(values) => {
          detach(
            confirm(values, pageSignal),
            Reason.DomCallback,
            "confirm people form",
          );
        }}
      />
    </ChatCard>
  );
}
