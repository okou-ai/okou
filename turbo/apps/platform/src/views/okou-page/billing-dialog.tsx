import {
  useGet,
  useSet,
  useLastLoadable,
  useLastResolved,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { Input, Switch } from "@okouai/ui";
import {
  autoRechargeConfig$,
  autoRechargeDirty$,
  autoRechargeDraft$,
  discardAutoRecharge$,
  saveAutoRecharge$,
  updateAutoRechargeDraft$,
} from "../../signals/okou-page/billing.ts";
import { UnsavedBar } from "./unsaved-bar.tsx";
import { usdFormat$ } from "../../signals/locale-formatters.ts";

const CREDITS_PER_DOLLAR = 1000;

function onDigitsChange(onValue: (next: string) => void) {
  return (e: React.ChangeEvent<HTMLInputElement>) => {
    const v = e.target.value;
    if (v === "" || /^\d+$/.test(v)) {
      onValue(v);
    }
  };
}

function AutoRechargeFields({
  amountValue,
  dollarAmount,
  onAmountChange,
  onThresholdChange,
  thresholdValue,
}: {
  readonly amountValue: string;
  readonly dollarAmount: string;
  readonly onAmountChange: (v: string) => void;
  readonly onThresholdChange: (v: string) => void;
  readonly thresholdValue: string;
}) {
  const { t } = useTranslation();
  const inputRowClass = "h-9 w-[200px] shrink-0";
  return (
    <>
      <div className="h-0 border-t border-t-gray-400 mx-5" />
      <div className="flex items-center justify-between gap-4 px-5 py-4">
        <div className="min-w-0">
          <p className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.billing.autoRecharge.thresholdTitle;
            })}
          </p>
          <p className="text-[13px] text-muted-foreground mt-0.5">
            {t(($) => {
              return $.billing.autoRecharge.thresholdDescription;
            })}
          </p>
        </div>
        <Input
          type="text"
          inputMode="numeric"
          value={thresholdValue}
          onChange={onDigitsChange(onThresholdChange)}
          placeholder={t(($) => {
            return $.billing.autoRecharge.thresholdPlaceholder;
          })}
          className={inputRowClass}
          aria-label={t(($) => {
            return $.billing.autoRecharge.thresholdAria;
          })}
        />
      </div>
      <div className="h-0 border-t border-t-gray-400 mx-5" />
      <div className="flex items-center justify-between gap-4 px-5 py-4">
        <div className="min-w-0 flex flex-col gap-1">
          <span className="text-xl font-semibold tabular-nums tracking-tight text-foreground">
            {dollarAmount}
          </span>
          <p className="text-[13px] font-normal text-muted-foreground">
            {t(($) => {
              return $.billing.autoRecharge.amountTitle;
            })}
          </p>
        </div>
        <div className="relative w-[200px] shrink-0">
          <Input
            type="text"
            inputMode="numeric"
            value={amountValue}
            onChange={onDigitsChange(onAmountChange)}
            placeholder="100000"
            className={`${inputRowClass} pr-[4.25rem] tabular-nums`}
            aria-label={t(($) => {
              return $.billing.autoRecharge.amountAria;
            })}
          />
          <span
            className="pointer-events-none absolute right-3 top-1/2 -translate-y-1/2 text-[13px] text-muted-foreground"
            aria-hidden
          >
            {t(($) => {
              return $.billing.common.credits;
            })}
          </span>
        </div>
      </div>
    </>
  );
}

function resolveAutoRechargeFormValues(
  loading: boolean,
  enabled: boolean,
  thresholdNum: number,
  amountNum: number,
) {
  if (loading) {
    return null;
  }
  if (!enabled) {
    return { enabled: false as const };
  }
  if (
    !Number.isFinite(thresholdNum) ||
    thresholdNum <= 0 ||
    !Number.isFinite(amountNum) ||
    amountNum < CREDITS_PER_DOLLAR
  ) {
    return null;
  }
  return { enabled: true as const, threshold: thresholdNum, amount: amountNum };
}

export function AutoRechargeSection({
  allowed,
  loading = false,
}: {
  allowed: boolean;
  loading?: boolean;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const configLoadable = useLastLoadable(autoRechargeConfig$);
  const config =
    configLoadable.state === "hasData"
      ? configLoadable.data
      : {
          enabled: false,
          threshold: "",
          amount: "",
          disabledReason: undefined,
        };

  const draft = useGet(autoRechargeDraft$);
  const updateDraft = useSet(updateAutoRechargeDraft$);
  const dirty = useLastResolved(autoRechargeDirty$) ?? false;
  const discard = useSet(discardAutoRecharge$);
  const [saveLoadable, doSave] = useLoadableSet(saveAutoRecharge$);
  const saving = saveLoadable.state === "loading";
  const usdFormat = useGet(usdFormat$);

  if (!allowed) {
    return null;
  }

  const displayEnabled = draft.enabled ?? config.enabled;
  const thresholdValue = draft.threshold ?? config.threshold;
  const amountValue = draft.amount ?? config.amount;
  const amountNum = Number(amountValue);
  const dollarAmount = usdFormat.format(
    Number.isFinite(amountNum) && amountNum > 0
      ? amountNum / CREDITS_PER_DOLLAR
      : 0,
  );
  const formValues = resolveAutoRechargeFormValues(
    loading,
    displayEnabled,
    Number(thresholdValue || config.threshold),
    amountNum,
  );

  return (
    <>
      <section className="flex flex-col gap-3">
        <h3 className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.billing.autoRecharge.title;
          })}
        </h3>
        <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
          <div className="flex items-center justify-between gap-4 px-5 py-4">
            <div className="min-w-0">
              <p className="text-sm font-medium text-foreground">
                {t(($) => {
                  return $.billing.autoRecharge.automaticTopUps;
                })}
              </p>
              <p className="text-[13px] text-muted-foreground mt-0.5">
                {t(($) => {
                  return $.billing.autoRecharge.description;
                })}
              </p>
            </div>
            <Switch
              checked={displayEnabled}
              onCheckedChange={(v) => {
                updateDraft({ enabled: v === config.enabled ? undefined : v });
              }}
              disabled={loading || saving}
              className="shrink-0"
              aria-label={t(($) => {
                return $.billing.autoRecharge.enableAria;
              })}
            />
          </div>
          {config.disabledReason === "consecutive_failures" && (
            <p
              role="status"
              className="px-5 pb-4 text-[13px] text-amber-600 dark:text-amber-400"
            >
              {t(($) => {
                return $.billing.autoRecharge.disabledAfterFailures;
              })}
            </p>
          )}
          {displayEnabled && (
            <AutoRechargeFields
              amountValue={amountValue}
              dollarAmount={dollarAmount}
              thresholdValue={thresholdValue}
              onThresholdChange={(threshold) => {
                updateDraft({ threshold });
              }}
              onAmountChange={(amount) => {
                updateDraft({ amount });
              }}
            />
          )}
        </div>
      </section>
      {dirty && (
        <UnsavedBar
          pinning="scrollport"
          onDiscard={discard}
          onSave={() => {
            if (formValues) {
              detach(doSave(formValues, pageSignal), Reason.DomCallback);
            }
          }}
          saving={saving}
          saveDisabled={formValues === null}
          testId="auto-recharge-unsaved-bar"
        />
      )}
    </>
  );
}
