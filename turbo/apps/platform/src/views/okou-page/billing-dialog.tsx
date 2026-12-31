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
import {
  SettingsGroup,
  SettingsRow,
} from "./components/settings/settings-list.tsx";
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
  return (
    <>
      <SettingsRow
        below
        title={t(($) => {
          return $.billing.autoRecharge.thresholdTitle;
        })}
        description={t(($) => {
          return $.billing.autoRecharge.thresholdDescription;
        })}
      >
        <Input
          type="text"
          inputMode="numeric"
          value={thresholdValue}
          onChange={onDigitsChange(onThresholdChange)}
          placeholder={t(($) => {
            return $.billing.autoRecharge.thresholdPlaceholder;
          })}
          size="sm"
          className="w-48 tabular-nums"
          aria-label={t(($) => {
            return $.billing.autoRecharge.thresholdAria;
          })}
        />
      </SettingsRow>
      <SettingsRow
        below
        title={t(($) => {
          return $.billing.autoRecharge.amountTitle;
        })}
        description={<span className="tabular-nums">{dollarAmount}</span>}
      >
        <div className="relative w-48">
          <Input
            type="text"
            inputMode="numeric"
            value={amountValue}
            onChange={onDigitsChange(onAmountChange)}
            placeholder="100000"
            size="sm"
            className="pr-[4.25rem] tabular-nums"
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
      </SettingsRow>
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
      <SettingsGroup
        setting="auto-recharge"
        title={t(($) => {
          return $.billing.autoRecharge.title;
        })}
      >
        <SettingsRow
          title={t(($) => {
            return $.billing.autoRecharge.automaticTopUps;
          })}
          description={t(($) => {
            return $.billing.autoRecharge.description;
          })}
          status={
            config.disabledReason === "consecutive_failures" && (
              <p
                role="status"
                className="text-[13px] text-amber-600 dark:text-amber-400"
              >
                {t(($) => {
                  return $.billing.autoRecharge.disabledAfterFailures;
                })}
              </p>
            )
          }
        >
          <Switch
            size="compact"
            checked={displayEnabled}
            onCheckedChange={(v) => {
              updateDraft({ enabled: v === config.enabled ? undefined : v });
            }}
            disabled={loading || saving}
            aria-label={t(($) => {
              return $.billing.autoRecharge.enableAria;
            })}
          />
        </SettingsRow>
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
      </SettingsGroup>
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
