import { useGet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ExternalLink } from "lucide-react";
import { Badge, cn } from "@okouai/ui";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";
import { invoicesAsync$ } from "../../../../signals/okou-page/billing.ts";
import {
  monthYearFormat$,
  numericDateFormat$,
  usdFormat$,
} from "../../../../signals/locale-formatters.ts";

const ROW_GRID = "grid grid-cols-[1fr_8rem_6rem_3rem] gap-x-6 items-center";

function InvoiceRowsSkeleton() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.billing.invoices.loading;
      })}
      data-testid="invoice-list-skeleton"
    >
      {[0, 1, 2].map((row) => {
        return (
          <div key={row}>
            {row > 0 && <div className="h-0 border-t border-t-gray-400 mx-4" />}
            <div className={cn(ROW_GRID, "px-4 py-3")}>
              <div className="flex items-center gap-3">
                <Skeleton className="h-4 w-28" />
                <Skeleton className="h-5 w-14 rounded-lg" />
              </div>
              <Skeleton className="h-4 w-20" />
              <Skeleton className="h-4 w-14" />
              <div className="flex justify-end">
                <Skeleton className="h-7 w-7 rounded-lg" />
              </div>
            </div>
          </div>
        );
      })}
    </div>
  );
}

function InvoiceListHeader() {
  const { t } = useTranslation();
  return (
    <div className="sticky top-0 z-10 bg-card">
      <div
        className={cn(
          ROW_GRID,
          "px-4 py-3 text-sm font-medium text-foreground",
        )}
      >
        <div className="text-left">
          {t(($) => {
            return $.billing.invoices.invoice;
          })}
        </div>
        <div className="text-left">
          {t(($) => {
            return $.billing.invoices.date;
          })}
        </div>
        <div className="text-left">
          {t(($) => {
            return $.billing.invoices.amount;
          })}
        </div>
        <div />
      </div>
      <div className="h-0 border-t border-t-gray-400 mx-4" />
    </div>
  );
}

export function OrgInvoicesTab() {
  const { t } = useTranslation();
  const invoicesLoadable = useLastLoadable(invoicesAsync$);
  const dateFormat = useGet(numericDateFormat$);
  const monthFormat = useGet(monthYearFormat$);
  const usdFormat = useGet(usdFormat$);
  const loading = invoicesLoadable.state === "loading";

  const invoices =
    invoicesLoadable.state === "hasData" ? invoicesLoadable.data.invoices : [];

  if (!loading && invoices.length === 0) {
    return (
      <div className="flex flex-col gap-4">
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.billing.invoices.empty;
          })}
        </p>
      </div>
    );
  }

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-4">
      {/* Own scrolling and confine the header's overlap to the invoice rows. */}
      <div className="isolate min-h-0 overflow-auto scroll-pt-12 rounded-[10px] bg-card border border-surface-border">
        <div className="min-w-[36rem]">
          <InvoiceListHeader />

          {loading && <InvoiceRowsSkeleton />}

          {invoices.map((inv, i) => {
            const invoiceDate = new Date(inv.date * 1000);
            const invoiceMonth = monthFormat.format(invoiceDate);
            const invoiceNumber = inv.number ?? inv.id;
            const formattedAmount = usdFormat.format(inv.amount / 100);
            const normalizedStatus = inv.status?.trim().toLowerCase() ?? null;
            const statusLabel = normalizedStatus
              ? `${normalizedStatus.charAt(0).toUpperCase()}${normalizedStatus.slice(1).replaceAll("_", " ")}`
              : null;
            const isPaid = normalizedStatus === "paid";
            const isOverdueOrFailed =
              normalizedStatus === "past_due" ||
              normalizedStatus === "uncollectible";
            const openLabel = t(
              ($) => {
                return $.billing.invoices.openInvoice;
              },
              { month: invoiceMonth },
            );
            const rowAriaLabel = [
              openLabel,
              invoiceNumber,
              statusLabel,
              formattedAmount,
            ]
              .filter((part): part is string => {
                return Boolean(part);
              })
              .join(", ");
            const rowContent = (
              <>
                <div className="flex items-center gap-3 min-w-0">
                  <span className="text-sm font-medium text-foreground truncate">
                    {invoiceNumber}
                  </span>
                  {statusLabel &&
                    (isPaid ? (
                      <span className="text-xs text-muted-foreground">
                        {statusLabel}
                      </span>
                    ) : (
                      <Badge
                        className={cn(
                          "text-xs font-medium text-muted-foreground",
                          isOverdueOrFailed && "text-destructive",
                        )}
                      >
                        {statusLabel}
                      </Badge>
                    ))}
                </div>
                <div className="text-left text-sm text-muted-foreground tabular-nums">
                  {dateFormat.format(invoiceDate)}
                </div>
                <div className="text-left text-sm text-foreground tabular-nums">
                  {formattedAmount}
                </div>
                <div className="flex justify-end">
                  <span
                    aria-hidden="true"
                    className={cn(
                      "flex h-7 w-7 items-center justify-center rounded-lg transition-colors",
                      inv.hostedInvoiceUrl
                        ? "text-muted-foreground group-hover/invoice:text-foreground"
                        : "text-muted-foreground/30",
                    )}
                  >
                    <ExternalLink size={14} />
                  </span>
                </div>
              </>
            );
            return (
              <div key={inv.id}>
                {i > 0 && (
                  <div className="h-0 border-t border-t-gray-400 mx-4" />
                )}
                {inv.hostedInvoiceUrl ? (
                  <a
                    href={inv.hostedInvoiceUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    aria-label={rowAriaLabel}
                    className={cn(
                      ROW_GRID,
                      "group/invoice px-4 py-3 text-left transition-colors hover:bg-state-hover active:bg-state-pressed focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
                    )}
                  >
                    {rowContent}
                  </a>
                ) : (
                  <div className={cn(ROW_GRID, "px-4 py-3")}>{rowContent}</div>
                )}
              </div>
            );
          })}
        </div>
      </div>
    </div>
  );
}
