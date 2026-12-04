import type { ReactElement } from "react";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ArrowRight, Check } from "lucide-react";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";

import {
  numberFormat$,
  usdWholeFormat$,
} from "../../signals/locale-formatters.ts";

const CREDITS_PER_DOLLAR = 1000;

function PayAsYouGoSummary({
  amount,
  credits,
}: {
  readonly amount: string;
  readonly credits: number;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return (
    <div className="grid min-w-0 grid-cols-2 items-end gap-6">
      <div className="min-w-0">
        <p className="break-words text-3xl font-medium tracking-tight tabular-nums text-foreground">
          {numberFormat.format(credits)}
        </p>
        <p className="mt-1 text-sm text-muted-foreground">
          {t(($) => {
            return $.billing.plans.usagePacks.credits;
          })}
        </p>
      </div>
      <div className="min-w-0 text-right">
        <p className="break-words text-3xl font-medium tracking-tight tabular-nums text-foreground">
          {amount}
        </p>
        <p className="mt-1 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.billing.payAsYouGo.oneTime;
          })}
        </p>
      </div>
    </div>
  );
}

function PayAsYouGoBenefits() {
  const { t } = useTranslation();
  const benefits = [
    t(($) => {
      return $.chat.billing.payAsYouGo.noSubscriptionTitle;
    }),
    t(($) => {
      return $.chat.billing.payAsYouGo.neverExpireTitle;
    }),
    t(($) => {
      return $.chat.billing.payAsYouGo.flexibleTitle;
    }),
  ];
  return (
    <ul className="grid min-w-0 gap-2.5">
      {benefits.map((benefit) => {
        return (
          <li
            key={benefit}
            className="flex items-start gap-2.5 text-sm text-foreground"
          >
            <Check
              aria-hidden="true"
              size={16}
              className="mt-0.5 shrink-0 text-muted-foreground"
            />
            {benefit}
          </li>
        );
      })}
    </ul>
  );
}

function PayAsYouGoProOption({
  onComparePlans,
}: {
  readonly onComparePlans: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-1 border-t border-t-gray-400 pt-4">
      <div className="flex min-w-0 flex-wrap items-center justify-between gap-x-3 gap-y-1">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.chat.billing.payAsYouGo.proTitle;
          })}
        </p>
        <DialogClose
          render={
            <Button
              type="button"
              variant="link"
              className="h-auto min-h-8 max-w-full justify-start whitespace-normal px-0 py-1 text-left"
            />
          }
          onClick={onComparePlans}
        >
          {t(($) => {
            return $.chat.billing.comparePlans;
          })}
          <ArrowRight aria-hidden="true" />
        </DialogClose>
      </div>
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.chat.billing.payAsYouGo.proHint;
        })}
      </p>
    </div>
  );
}

/** Explain a free workspace's one-time top-up before starting checkout. */
export function PayAsYouGoDialog({
  credits,
  trigger,
  onContinue,
  onComparePlans,
}: {
  readonly credits: number;
  readonly trigger: ReactElement;
  readonly onContinue: (newTab: boolean) => void;
  readonly onComparePlans: () => void;
}) {
  const { t } = useTranslation();
  const usdWholeFormat = useGet(usdWholeFormat$);
  const amount = usdWholeFormat.format(credits / CREDITS_PER_DOLLAR);
  return (
    <Dialog>
      <DialogTrigger render={trigger} />
      <DialogContent smMaxWidth={420} contentClassName="gap-5">
        <DialogHeader className="min-w-0 gap-0 pr-8 text-left">
          <DialogTitle className="break-words leading-tight">
            {t(($) => {
              return $.chat.billing.payAsYouGo.title;
            })}
          </DialogTitle>
          <DialogDescription className="sr-only">
            {t(($) => {
              return $.chat.billing.payAsYouGo.description;
            })}
          </DialogDescription>
        </DialogHeader>
        <PayAsYouGoSummary amount={amount} credits={credits} />
        <PayAsYouGoBenefits />
        <DialogClose
          render={
            <Button
              type="button"
              size="lg"
              className="h-auto min-h-10 w-full whitespace-normal break-words py-2 text-center"
            />
          }
          onClick={(event) => {
            onContinue(event.metaKey || event.ctrlKey);
          }}
        >
          {t(
            ($) => {
              return $.chat.billing.payAsYouGo.continue;
            },
            { amount },
          )}
        </DialogClose>
        <PayAsYouGoProOption onComparePlans={onComparePlans} />
      </DialogContent>
    </Dialog>
  );
}
