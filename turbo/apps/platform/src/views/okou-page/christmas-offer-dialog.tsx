import type { ReactElement } from "react";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowRight, Check, Copy, TreePine, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  IconButton,
} from "@okouai/ui";
import { org$ } from "../../signals/org.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  CHRISTMAS_OFFER_CODE,
  copyChristmasOfferCode$,
} from "../../signals/okou-page/christmas-offer.ts";
import { christmasOfferHeroImg, christmasOfferUrl } from "./christmas-offer.ts";

function ChristmasOfferCodeRow() {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [copyState, copyCode] = useLoadableSet(copyChristmasOfferCode$);
  const copied = copyState.state === "hasData" && copyState.data;
  const copyFailed = copyState.state === "hasData" && !copyState.data;

  return (
    <div className="grid gap-1.5">
      <div className="flex items-center justify-between gap-3 rounded-xl bg-nested-fill py-2.5 pr-2.5 pl-4">
        <span className="font-mono text-base font-semibold tracking-wider text-foreground">
          {CHRISTMAS_OFFER_CODE}
        </span>
        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={copyState.state === "loading"}
          className="h-8 shrink-0 gap-1.5 bg-card px-3 text-xs font-medium"
          onClick={() => {
            detach(copyCode(pageSignal), Reason.DomCallback);
          }}
        >
          {copied ? (
            <Check aria-hidden="true" className="size-3.5" />
          ) : (
            <Copy aria-hidden="true" className="size-3.5" />
          )}
          {copied
            ? t(($) => {
                return $.billing.christmasOffer.copied;
              })
            : t(($) => {
                return $.billing.christmasOffer.copy;
              })}
        </Button>
      </div>
      {copyFailed && (
        <p className="text-xs text-destructive" role="alert">
          {t(($) => {
            return $.billing.christmasOffer.copyFailed;
          })}
        </p>
      )}
    </div>
  );
}

/** Modal presenting the CHRISTMAS20 holiday promo code and billing handoff. */
export function ChristmasOfferDialog({
  trigger,
}: {
  readonly trigger: ReactElement;
}) {
  const { t, i18n } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const orgLoadable = useLastLoadable(org$);
  const isAdmin =
    orgLoadable.state === "hasData" && orgLoadable.data?.role === "admin";
  const openSettingsDialogAt = useSet(openSettingsDialogAt$);
  const offerUrl = christmasOfferUrl(i18n.resolvedLanguage ?? i18n.language);

  const handleOpenBilling = () => {
    detach(openSettingsDialogAt("billing", pageSignal), Reason.DomCallback);
  };

  return (
    <Dialog>
      <DialogTrigger render={trigger} />
      <DialogContent
        maxWidth={420}
        contentClassName="gap-5 max-[360px]:p-5"
        showCloseButton={false}
      >
        <div
          aria-hidden="true"
          className="-mx-6 -mt-6 flex h-44 items-center justify-center bg-illustration-canvas max-[360px]:-mx-5 max-[360px]:-mt-5"
        >
          <img
            src={christmasOfferHeroImg}
            alt=""
            width={960}
            height={640}
            decoding="async"
            className="h-44 w-64 max-w-full object-contain"
          />
        </div>
        <DialogHeader className="min-w-0 gap-1.5 text-left">
          <p className="text-xs font-medium text-muted-foreground">
            {t(($) => {
              return $.billing.christmasOffer.eyebrow;
            })}
          </p>
          <DialogTitle className="break-words text-xl leading-7 font-semibold tracking-tight">
            {t(($) => {
              return $.billing.christmasOffer.title;
            })}
          </DialogTitle>
          <DialogDescription className="text-[13.5px] leading-5 text-muted-foreground">
            {t(($) => {
              return $.billing.christmasOffer.description;
            })}
          </DialogDescription>
        </DialogHeader>
        <ChristmasOfferCodeRow />
        {isAdmin && (
          <DialogClose
            render={
              <Button
                type="button"
                size="lg"
                className="h-auto min-h-10 w-full whitespace-normal break-words py-2 text-center"
              />
            }
            onClick={handleOpenBilling}
          >
            {t(($) => {
              return $.billing.christmasOffer.openBilling;
            })}
          </DialogClose>
        )}
        <div className="grid min-w-0 gap-2.5 border-t border-divider pt-4">
          <p className="text-xs leading-5 text-muted-foreground">
            {t(($) => {
              return $.billing.christmasOffer.terms;
            })}
          </p>
          <a
            href={offerUrl}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex w-fit items-center gap-1 text-xs font-medium text-foreground transition-colors hover:text-brand-text"
          >
            {t(($) => {
              return $.billing.christmasOffer.exploreMusicBox;
            })}
            <ArrowRight aria-hidden="true" className="size-3.5" />
          </a>
        </div>
        <DialogClose
          render={
            <IconButton
              type="button"
              aria-label={t(($) => {
                return $.actions.close;
              })}
              className="absolute top-4 right-4 text-brand-dark-gray hover:bg-brand-charcoal/5 hover:text-brand-charcoal"
            />
          }
        >
          <X aria-hidden="true" size={18} />
        </DialogClose>
      </DialogContent>
    </Dialog>
  );
}

/** Holiday promo bar spanning the eligible Pro and Team columns in Choose a plan. */
export function ChristmasOfferPricingBanner() {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [copyState, copyCode] = useLoadableSet(copyChristmasOfferCode$);
  const copied = copyState.state === "hasData" && copyState.data;
  const actionLabel = copied
    ? t(($) => {
        return $.billing.christmasOffer.copied;
      })
    : t(($) => {
        return $.billing.christmasOffer.copy;
      });

  return (
    <div
      data-testid="christmas-offer-pricing-banner"
      className="flex min-h-9 w-full flex-wrap items-center justify-between gap-x-3 gap-y-1.5 rounded-2xl border border-emerald-950/12 bg-sky-50 py-1 pr-1 pl-3 text-xs text-emerald-950 sm:rounded-full dark:border-sky-200/20 dark:bg-sky-950 dark:text-sky-100"
    >
      <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-0.5">
        <span className="inline-flex items-center gap-1.5 font-semibold">
          <TreePine
            aria-hidden="true"
            className="size-3.5 shrink-0 text-emerald-800 dark:text-sky-200"
          />
          {t(($) => {
            return $.billing.christmasOffer.title;
          })}
        </span>
        <span className="text-emerald-950/70 dark:text-sky-100/70">
          {t(($) => {
            return $.billing.christmasOffer.eyebrow;
          })}
        </span>
      </div>
      <button
        type="button"
        disabled={copyState.state === "loading"}
        aria-label={actionLabel}
        className="inline-flex h-7 shrink-0 items-center gap-1.5 rounded-full border border-emerald-950/10 bg-card px-2.5 font-mono text-[11.5px] font-semibold tracking-wider text-foreground transition-colors hover:border-emerald-950/25 hover:bg-muted/40 disabled:opacity-60 dark:border-sky-200/20 dark:hover:border-sky-200/40 dark:hover:bg-sky-900"
        onClick={() => {
          detach(copyCode(pageSignal), Reason.DomCallback);
        }}
      >
        <span>{CHRISTMAS_OFFER_CODE}</span>
        {copied ? (
          <Check
            aria-hidden="true"
            className="size-3 shrink-0 text-emerald-700 dark:text-emerald-300"
          />
        ) : (
          <Copy
            aria-hidden="true"
            className="size-3 shrink-0 text-muted-foreground"
          />
        )}
      </button>
    </div>
  );
}
