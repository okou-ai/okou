import type { BillingInvoicesResponse } from "@okouai/api-contracts/contracts/billing";
import { LoadErrorRow, surfaceVariants } from "@okouai/ui";
import { useGet, useLastLoadable } from "ccstate-react";
import { ExternalLink } from "lucide-react";
import { useTranslation } from "react-i18next";
import { invoicesAsync$ } from "../../../../signals/okou-page/billing.ts";
import {
  monthYearFormat$,
  numericDateFormat$,
  usdFormat$,
} from "../../../../signals/locale-formatters.ts";
import {
  RecordRow,
  RecordTable,
  RecordTableState,
} from "../settings/record-table.tsx";

type Invoice = BillingInvoicesResponse["invoices"][number];

function useInvoiceStatus(status: string | null) {
  const { t } = useTranslation();
  switch (status) {
    case null: {
      return null;
    }
    case "draft": {
      return {
        label: t(($) => {
          return $.billing.invoices.status.draft;
        }),
        tone: "neutral" as const,
      };
    }
    case "open": {
      return {
        label: t(($) => {
          return $.billing.invoices.status.open;
        }),
        tone: "warning" as const,
      };
    }
    case "paid": {
      return {
        label: t(($) => {
          return $.billing.invoices.status.paid;
        }),
        tone: "neutral" as const,
      };
    }
    case "past_due": {
      return {
        label: t(($) => {
          return $.billing.invoices.status.past_due;
        }),
        tone: "danger" as const,
      };
    }
    case "uncollectible": {
      return {
        label: t(($) => {
          return $.billing.invoices.status.uncollectible;
        }),
        tone: "danger" as const,
      };
    }
    case "void": {
      return {
        label: t(($) => {
          return $.billing.invoices.status.void;
        }),
        tone: "neutral" as const,
      };
    }
    default: {
      // A status Stripe adds later stays readable until it is translated.
      return { label: status.replaceAll("_", " "), tone: "neutral" as const };
    }
  }
}

function InvoiceRow({ invoice }: { readonly invoice: Invoice }) {
  const { t } = useTranslation();
  const dateFormat = useGet(numericDateFormat$);
  const monthFormat = useGet(monthYearFormat$);
  const usdFormat = useGet(usdFormat$);
  const date = new Date(invoice.date * 1000);
  const number = invoice.number ?? invoice.id;
  const { hostedInvoiceUrl } = invoice;
  const openLabel = t(
    ($) => {
      return $.billing.invoices.openInvoice;
    },
    { month: monthFormat.format(date) },
  );
  return (
    <RecordRow
      name={
        hostedInvoiceUrl ? (
          <a
            href={hostedInvoiceUrl}
            target="_blank"
            rel="noopener noreferrer"
            aria-label={`${openLabel}, ${number}`}
            data-invoice-open
            className="flex min-w-0 items-center gap-1.5 rounded-sm text-foreground no-underline outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2"
          >
            <span className="truncate">{number}</span>
            <ExternalLink
              aria-hidden="true"
              className="size-3.5 shrink-0 text-muted-foreground"
            />
          </a>
        ) : (
          <span className="truncate">{number}</span>
        )
      }
      status={useInvoiceStatus(invoice.status)}
      date={dateFormat.format(date)}
      amount={usdFormat.format(invoice.amount / 100)}
      onClick={
        hostedInvoiceUrl
          ? (event) => {
              // The link itself keeps its native click and modified clicks.
              if (
                event.target instanceof Element &&
                event.target.closest("a")
              ) {
                return;
              }
              event.currentTarget
                .querySelector<HTMLElement>("[data-invoice-open]")
                ?.click();
            }
          : undefined
      }
    />
  );
}

export function OrgInvoicesTab() {
  const { t } = useTranslation();
  const invoicesLoadable = useLastLoadable(invoicesAsync$);
  const loading = invoicesLoadable.state === "loading";
  const invoices =
    invoicesLoadable.state === "hasData" ? invoicesLoadable.data.invoices : [];

  if (invoicesLoadable.state === "hasError") {
    return (
      <div className={surfaceVariants({ className: "px-5 py-3.5" })}>
        <LoadErrorRow
          message={t(($) => {
            return $.billing.invoices.loadError;
          })}
        />
      </div>
    );
  }

  if (!loading && invoices.length === 0) {
    return (
      <RecordTableState>
        {t(($) => {
          return $.billing.invoices.empty;
        })}
      </RecordTableState>
    );
  }

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <RecordTable
        label={t(($) => {
          return $.settings.dialog.sections.invoices.title;
        })}
        recordLabel={t(($) => {
          return $.billing.invoices.invoice;
        })}
        loading={loading}
        loadingLabel={t(($) => {
          return $.billing.invoices.loading;
        })}
        containerClassName="min-h-0"
      >
        {invoices.map((invoice) => {
          return <InvoiceRow key={invoice.id} invoice={invoice} />;
        })}
      </RecordTable>
    </div>
  );
}
