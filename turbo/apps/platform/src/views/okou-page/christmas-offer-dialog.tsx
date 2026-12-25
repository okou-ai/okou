import type { ReactElement, ReactNode } from "react";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowRight, Check, Copy, X } from "lucide-react";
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

function ChristmasOfferArtwork() {
  return (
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
  );
}

function ChristmasOfferFooter() {
  const { t, i18n } = useTranslation();
  const offerUrl = christmasOfferUrl(i18n.resolvedLanguage ?? i18n.language);

  return (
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
  );
}

function ChristmasOfferBody({
  header,
  primaryAction,
  closeControl,
}: {
  readonly header: ReactNode;
  readonly primaryAction?: ReactNode;
  readonly closeControl: ReactNode;
}) {
  return (
    <>
      <ChristmasOfferArtwork />
      {header}
      <ChristmasOfferCodeRow />
      {primaryAction}
      <ChristmasOfferFooter />
      {closeControl}
    </>
  );
}

/** Modal presenting the CHRISTMAS20 holiday promo code and billing handoff. */
export function ChristmasOfferDialog({
  trigger,
}: {
  readonly trigger: ReactElement;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const orgLoadable = useLastLoadable(org$);
  const isAdmin =
    orgLoadable.state === "hasData" && orgLoadable.data?.role === "admin";
  const openSettingsDialogAt = useSet(openSettingsDialogAt$);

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
        <ChristmasOfferBody
          header={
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
          }
          primaryAction={
            isAdmin ? (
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
            ) : undefined
          }
          closeControl={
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
          }
        />
      </DialogContent>
    </Dialog>
  );
}

/**
 * First-layer promo code overlay shown when the Upgrade / Choose a plan dialog
 * opens during the Christmas offer window, so users can copy CHRISTMAS20 before
 * proceeding into plan selection.
 */
export function ChristmasOfferPricingOverlay({
  onDismiss,
}: {
  readonly onDismiss: () => void;
}) {
  const { t } = useTranslation();

  return (
    <div
      data-testid="christmas-offer-pricing-overlay"
      className="absolute inset-0 z-20 flex items-center justify-center bg-background/75 p-4 backdrop-blur-xs"
    >
      <div className="relative flex max-h-full w-full max-w-[420px] flex-col gap-5 overflow-y-auto rounded-2xl border border-surface-border bg-card p-6 shadow-surface max-[360px]:p-5">
        <ChristmasOfferBody
          header={
            <div className="grid min-w-0 gap-1.5 text-left">
              <p className="text-xs font-medium text-muted-foreground">
                {t(($) => {
                  return $.billing.christmasOffer.eyebrow;
                })}
              </p>
              <h3 className="break-words text-xl leading-7 font-semibold tracking-tight text-foreground">
                {t(($) => {
                  return $.billing.christmasOffer.title;
                })}
              </h3>
              <p className="text-[13.5px] leading-5 text-muted-foreground">
                {t(($) => {
                  return $.billing.christmasOffer.description;
                })}
              </p>
            </div>
          }
          primaryAction={
            <Button
              type="button"
              size="lg"
              className="h-auto min-h-10 w-full whitespace-normal break-words py-2 text-center"
              onClick={onDismiss}
            >
              {t(($) => {
                return $.billing.christmasOffer.continueToPlans;
              })}
            </Button>
          }
          closeControl={
            <IconButton
              type="button"
              aria-label={t(($) => {
                return $.billing.christmasOffer.dismiss;
              })}
              className="absolute top-4 right-4 text-brand-dark-gray hover:bg-brand-charcoal/5 hover:text-brand-charcoal"
              onClick={onDismiss}
            >
              <X aria-hidden="true" size={18} />
            </IconButton>
          }
        />
      </div>
    </div>
  );
}
