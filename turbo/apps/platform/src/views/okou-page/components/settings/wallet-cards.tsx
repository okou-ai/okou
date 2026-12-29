import type { WalletPaymentMethod } from "@okouai/api-contracts/contracts/wallet";
import {
  Badge,
  buttonVariants,
  LoadErrorRow,
  surfaceVariants,
} from "@okouai/ui";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";
import { useLastLoadable } from "ccstate-react";
import { CreditCard, ExternalLink } from "lucide-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../../../lib/static-assets.ts";
import { walletCards$ } from "../../../../signals/okou-page/settings/wallet.ts";
import { RecordTableState } from "./record-table.tsx";
import { SettingsSectionHeading } from "./settings-section-heading.tsx";

const CARD_BRAND_ICONS: ReadonlyMap<string, string> = new Map([
  ["visa", "visa-8d837bb887be.svg"],
  ["mastercard", "mastercard-1c8f56fb410e.svg"],
  ["amex", "amex-c9e69fc83a30.svg"],
  ["discover", "discover-8ef8d5002bc7.svg"],
  ["diners", "diners-3fff05e537bf.svg"],
  ["jcb", "jcb-5feacae1824b.svg"],
  ["unionpay", "unionpay-9352f48b6796.svg"],
]);

function WalletCardRow({ method }: { readonly method: WalletPaymentMethod }) {
  const { t } = useTranslation();
  const card = method.cardSummary;
  const icon = card && CARD_BRAND_ICONS.get(card.brand.toLowerCase());
  return (
    <li className="relative flex flex-wrap items-center gap-x-3 gap-y-2 px-3 py-3 not-first:before:absolute not-first:before:inset-x-3 not-first:before:top-0 not-first:before:h-px not-first:before:bg-divider/50">
      <div className="relative flex h-9 w-12 shrink-0 items-center justify-center overflow-hidden rounded-lg border border-surface-border bg-gray-50 text-muted-foreground">
        <CreditCard size={20} aria-hidden="true" />
        {icon && (
          <img
            key={icon}
            src={platformStaticAssetUrl(
              `views/okou-page/components/settings/card-brands/${icon}`,
            )}
            alt=""
            className="absolute inset-0 h-full w-full bg-[#ffffff] object-contain"
            onError={(event) => {
              event.currentTarget.hidden = true;
            }}
          />
        )}
      </div>
      <div className="min-w-0 flex-1">
        <div className="flex flex-wrap items-center gap-2">
          <span className="min-w-0 break-words text-sm font-medium text-foreground">
            {method.nickname || method.name}
          </span>
          {method.isDefault && (
            <Badge className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.wallet.cards.default;
              })}
            </Badge>
          )}
        </div>
        {card && (
          <p className="mt-1 text-sm text-muted-foreground">
            <span className="capitalize">{card.brand}</span>
            {" ···· "}
            {card.last4}
          </p>
        )}
      </div>
    </li>
  );
}

export function WalletCards() {
  const { t } = useTranslation();
  const cards = useLastLoadable(walletCards$);
  const title = t(($) => {
    return $.settings.wallet.cards.title;
  });
  return (
    <section aria-label={title} className="flex flex-col gap-3">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <SettingsSectionHeading
          title={title}
          description={t(($) => {
            return $.settings.wallet.cards.description;
          })}
        />
        <a
          href="https://app.link.com/wallet"
          target="_blank"
          rel="noopener noreferrer"
          className={buttonVariants({ variant: "neutral", size: "sm" })}
        >
          {t(($) => {
            return $.settings.wallet.cards.manage;
          })}
          <ExternalLink aria-hidden="true" />
        </a>
      </div>
      {cards.state === "loading" ? (
        <div
          role="status"
          className={surfaceVariants({ className: "space-y-3 px-5 py-4" })}
        >
          <span className="sr-only">
            {t(($) => {
              return $.settings.wallet.cards.loading;
            })}
          </span>
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-10 w-full" />
        </div>
      ) : cards.state === "hasError" ? (
        <LoadErrorRow
          message={t(($) => {
            return $.settings.wallet.cards.loadError;
          })}
        />
      ) : cards.data.length === 0 ? (
        <RecordTableState>
          {t(($) => {
            return $.settings.wallet.cards.empty;
          })}
        </RecordTableState>
      ) : (
        <ul
          aria-label={title}
          className={surfaceVariants({ className: "overflow-hidden p-2" })}
        >
          {cards.data.map((method) => {
            return <WalletCardRow key={method.id} method={method} />;
          })}
        </ul>
      )}
    </section>
  );
}
