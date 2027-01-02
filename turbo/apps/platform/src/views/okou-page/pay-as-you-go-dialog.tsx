import type { ReactElement } from "react";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ArrowRight } from "lucide-react";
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
import {
  DialogIllustrationBand,
  DialogIllustrationClose,
} from "../components/dialog-illustration.tsx";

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
    <div className="grid min-w-0 gap-2">
      <div className="grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-baseline gap-4 text-2xl leading-8 font-medium tracking-tight text-foreground tabular-nums max-[360px]:text-[22px]">
        <p className="min-w-0 break-words">
          {t(
            ($) => {
              return $.billing.plans.usagePacks.packCredits;
            },
            { credits: numberFormat.format(credits) },
          )}
        </p>
        <p className="whitespace-nowrap text-right">{amount}</p>
      </div>
      <div className="grid gap-0.5 text-[13px] leading-5 text-muted-foreground">
        <p>
          {t(($) => {
            return $.chat.billing.payAsYouGo.oneTime;
          })}
          {" · "}
          {t(($) => {
            return $.chat.billing.payAsYouGo.noSubscriptionTitle;
          })}
        </p>
        <p>
          {t(($) => {
            return $.chat.billing.payAsYouGo.neverExpireTitle;
          })}
          {" · "}
          {t(($) => {
            return $.chat.billing.payAsYouGo.flexibleTitle;
          })}
        </p>
      </div>
    </div>
  );
}

function PayAsYouGoProOption({
  onComparePlans,
}: {
  readonly onComparePlans: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-1.5 border-t border-t-gray-400 pt-4">
      <div className="flex min-w-0 flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
        <p className="text-sm font-medium text-foreground max-[360px]:text-[13px]">
          {t(($) => {
            return $.chat.billing.payAsYouGo.proTitle;
          })}
        </p>
        <DialogClose
          render={
            <Button
              type="button"
              variant="link"
              className="h-auto min-h-7 max-w-full justify-start whitespace-normal px-0 py-1 text-left font-normal max-[360px]:text-xs [&_svg]:size-3.5"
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
      <p className="text-[13px] leading-5 text-muted-foreground">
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
      <DialogContent
        maxWidth={420}
        contentClassName="gap-5 max-[360px]:p-5"
        showCloseButton={false}
      >
        <DialogIllustrationBand
          name="pay-as-you-go"
          className="max-[360px]:-mx-5 max-[360px]:-mt-5"
        />
        <DialogHeader className="min-w-0 gap-0 pr-8 text-left">
          <DialogTitle className="break-words leading-6">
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
        <DialogIllustrationClose />
      </DialogContent>
    </Dialog>
  );
}
