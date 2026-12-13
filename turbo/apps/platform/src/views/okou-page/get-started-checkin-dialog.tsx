import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import {
  checkinConfirmation$,
  checkinConfirmationFinalFocus$,
  closeCheckinConfirmation$,
  getStartedSummary$,
} from "../../signals/okou-page/get-started.ts";
import { QuestFigure } from "./get-started-quest-shell.tsx";

/** The receipt outlives the menu and any subsequent reward-status refresh. */
export function GetStartedCheckinDialog() {
  const { t } = useTranslation();
  const confirmation = useGet(checkinConfirmation$);
  const close = useSet(closeCheckinConfirmation$);
  const finalFocus = useSet(checkinConfirmationFinalFocus$);
  const numberFormat = useGet(numberFormat$);
  if (!confirmation) {
    return null;
  }
  const receipt = confirmation.receipt;

  return (
    <Dialog
      open={confirmation.open}
      onOpenChange={(open) => {
        if (!open) {
          close();
        }
      }}
    >
      <DialogContent smMaxWidth={680} finalFocus={finalFocus}>
        <div className="-m-6 flex min-h-72 items-stretch">
          <div className="hidden sm:contents">
            <QuestFigure art="checkinWeek" />
          </div>
          <div className="flex min-w-0 flex-1 flex-col gap-3 p-6">
            <DialogHeader>
              <DialogTitle className="pr-7">
                {t(($) => {
                  return $.chat.homePage.getStarted.intro.checkin.title;
                })}
              </DialogTitle>
              <div className="min-h-5 text-sm text-muted-foreground">
                {"streak" in receipt ? (
                  <Streak amount={receipt.streak} />
                ) : (
                  <CampaignStreak />
                )}
              </div>
            </DialogHeader>
            {"rewardAmount" in receipt && (
              <p className="text-2xl font-semibold tabular-nums tracking-tight text-brand-text">
                {t(
                  ($) => {
                    return $.chat.homePage.getStarted.intro.checkin.amount;
                  },
                  {
                    amount: numberFormat.format(receipt.rewardAmount),
                  },
                )}
              </p>
            )}
            <DialogDescription>
              {t(($) => {
                return "rewardAmount" in receipt
                  ? $.chat.homePage.getStarted.intro.checkin.description
                  : $.chat.homePage.getStarted.intro.checkin.pendingDescription;
              })}
            </DialogDescription>
            <DialogFooter className="mt-auto">
              <DialogClose render={<Button type="button" />}>
                {t(($) => {
                  return $.chat.homePage.getStarted.intro.checkin.confirm;
                })}
              </DialogClose>
            </DialogFooter>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

function CampaignStreak() {
  const summary = useLastResolved(getStartedSummary$);
  return <Streak amount={summary?.checkinStreak ?? 0} />;
}

function Streak({ amount }: { amount: number }) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return amount > 0
    ? t(
        ($) => {
          return $.chat.homePage.getStarted.streak;
        },
        { amount: numberFormat.format(amount) },
      )
    : null;
}
