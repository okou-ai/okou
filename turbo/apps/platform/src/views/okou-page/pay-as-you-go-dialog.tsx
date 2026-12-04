import type { ReactElement } from "react";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { CalendarX, Coins, InfinityIcon } from "lucide-react";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";

import {
  numberFormat$,
  usdWholeFormat$,
} from "../../signals/locale-formatters.ts";

const CREDITS_PER_DOLLAR = 1000;

const VALUE_ROW_CLASS = "flex min-w-0 items-start gap-2.5 py-2.5";
const FOOTER_BUTTON_CLASS =
  "h-auto min-h-9 w-full min-w-0 whitespace-normal break-words py-2 text-center sm:w-auto";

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
    <>
      <div className="grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-border py-3.5">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.chat.billing.payAsYouGo.youPay;
          })}
        </p>
        <p className="text-right text-3xl font-light tracking-tight tabular-nums text-foreground">
          {amount}
        </p>
      </div>
      <div className="grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-[hsl(var(--gray-100))] py-2.5">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.billing.credits.creditsAdded;
          })}
        </p>
        <p className="text-right text-sm font-medium tabular-nums text-foreground">
          +{numberFormat.format(credits)}
        </p>
      </div>
    </>
  );
}

function PayAsYouGoValueRows({ minimum }: { readonly minimum: string }) {
  const { t } = useTranslation();
  const valueRows = [
    {
      icon: CalendarX,
      title: t(($) => {
        return $.chat.billing.payAsYouGo.noSubscriptionTitle;
      }),
      body: t(($) => {
        return $.chat.billing.payAsYouGo.noSubscriptionBody;
      }),
    },
    {
      icon: InfinityIcon,
      title: t(($) => {
        return $.chat.billing.payAsYouGo.neverExpireTitle;
      }),
      body: t(($) => {
        return $.chat.billing.payAsYouGo.neverExpireBody;
      }),
    },
    {
      icon: Coins,
      title: t(($) => {
        return $.chat.billing.payAsYouGo.flexibleTitle;
      }),
      body: t(
        ($) => {
          return $.chat.billing.payAsYouGo.flexibleBody;
        },
        { minimum },
      ),
    },
  ];

  return (
    <ul className="min-w-0 border-t border-border pt-1">
      {valueRows.map(({ icon: Icon, title, body }) => {
        return (
          <li key={title} className={VALUE_ROW_CLASS}>
            <Icon
              aria-hidden="true"
              size={16}
              className="mt-0.5 shrink-0 text-muted-foreground"
            />
            <div className="min-w-0">
              <p className="text-sm font-medium text-foreground">{title}</p>
              <p className="text-sm text-muted-foreground">{body}</p>
            </div>
          </li>
        );
      })}
    </ul>
  );
}

/**
 * A free workspace meets top-ups for the first time on the out-of-credits
 * card. Explain what a small one-time purchase buys before checkout starts.
 */
export function PayAsYouGoDialog({
  credits,
  minimumCredits,
  trigger,
  onContinue,
  onComparePlans,
}: {
  readonly credits: number;
  readonly minimumCredits: number;
  readonly trigger: ReactElement;
  readonly onContinue: (newTab: boolean) => void;
  readonly onComparePlans: () => void;
}) {
  const { t } = useTranslation();
  const usdWholeFormat = useGet(usdWholeFormat$);
  const amount = usdWholeFormat.format(credits / CREDITS_PER_DOLLAR);
  const minimum = usdWholeFormat.format(minimumCredits / CREDITS_PER_DOLLAR);
  return (
    <Dialog>
      <DialogTrigger render={trigger} />
      <DialogContent smMaxWidth={420}>
        <DialogHeader className="min-w-0 pr-8">
          <DialogTitle className="break-words leading-tight">
            {t(($) => {
              return $.chat.billing.payAsYouGo.title;
            })}
          </DialogTitle>
          <DialogDescription className="break-words">
            {t(($) => {
              return $.chat.billing.payAsYouGo.description;
            })}
          </DialogDescription>
        </DialogHeader>

        <div className="mt-1 min-w-0">
          <PayAsYouGoSummary amount={amount} credits={credits} />
          <PayAsYouGoValueRows minimum={minimum} />
          <p className="border-t border-[hsl(var(--gray-100))] pt-3 text-sm text-muted-foreground">
            {t(($) => {
              return $.chat.billing.payAsYouGo.proHint;
            })}{" "}
            <DialogClose
              render={
                <button
                  type="button"
                  className="font-medium text-foreground underline underline-offset-4"
                />
              }
              onClick={onComparePlans}
            >
              {t(($) => {
                return $.chat.billing.comparePlans;
              })}
            </DialogClose>
          </p>
        </div>

        <DialogFooter className="min-w-0">
          <DialogClose
            render={
              <Button
                type="button"
                variant="outline"
                className={FOOTER_BUTTON_CLASS}
              />
            }
          >
            {t(($) => {
              return $.billing.common.cancel;
            })}
          </DialogClose>
          <DialogClose
            render={<Button type="button" className={FOOTER_BUTTON_CLASS} />}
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
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
