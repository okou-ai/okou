import type {
  WalletPurchaseHistoryEntry,
  WalletTransaction,
} from "@okouai/api-contracts/contracts/wallet";
import { LoadErrorRow, surfaceVariants } from "@okouai/ui";
import { useGet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { currentLocale } from "../../../../i18n/index.ts";
import {
  numericDateFormat$,
  utcNumericDateFormat$,
} from "../../../../signals/locale-formatters.ts";
import { walletTransactions$ } from "../../../../signals/okou-page/settings/wallet.ts";
import { RecordRow, RecordTable, RecordTableState } from "./record-table.tsx";
import { SettingsGroupHeading } from "./settings-list.tsx";

function useRequestStatus(status: WalletPurchaseHistoryEntry["status"]) {
  const { t } = useTranslation();
  const labels = {
    creating: t(($) => {
      return $.settings.wallet.transactions.status.creating;
    }),
    created: t(($) => {
      return $.settings.wallet.transactions.status.created;
    }),
    pending_approval: t(($) => {
      return $.settings.wallet.transactions.status.pending_approval;
    }),
    requires_action: t(($) => {
      return $.settings.wallet.transactions.status.requires_action;
    }),
    approved: t(($) => {
      return $.settings.wallet.transactions.status.approved;
    }),
    submitted: t(($) => {
      return $.settings.wallet.transactions.status.submitted;
    }),
    succeeded: t(($) => {
      return $.settings.wallet.transactions.status.succeeded;
    }),
    failed: t(($) => {
      return $.settings.wallet.transactions.status.failed;
    }),
    denied: t(($) => {
      return $.settings.wallet.transactions.status.denied;
    }),
    expired: t(($) => {
      return $.settings.wallet.transactions.status.expired;
    }),
    canceled: t(($) => {
      return $.settings.wallet.transactions.status.canceled;
    }),
  };
  return {
    label: labels[status],
    tone:
      status === "failed" || status === "denied"
        ? ("danger" as const)
        : status === "pending_approval" || status === "requires_action"
          ? ("warning" as const)
          : ("neutral" as const),
  };
}

function useLinkStatus(status: string) {
  const { t } = useTranslation();
  const succeeded = ["posted", "succeeded", "completed", "settled"].includes(
    status,
  );
  const failed = ["failed", "declined"].includes(status);
  const label = succeeded
    ? t(($) => {
        return $.settings.wallet.transactions.status.succeeded;
      })
    : failed
      ? t(($) => {
          return $.settings.wallet.transactions.status.failed;
        })
      : status === "pending" ||
          status === "processing" ||
          status === "submitted"
        ? t(($) => {
            return $.settings.wallet.transactions.status.submitted;
          })
        : status === "canceled" || status === "cancelled"
          ? t(($) => {
              return $.settings.wallet.transactions.status.canceled;
            })
          : status === "refunded"
            ? t(($) => {
                return $.settings.wallet.transactions.refunded;
              })
            : t(($) => {
                return $.settings.wallet.transactions.unknownStatus;
              });
  return { label, tone: failed ? ("danger" as const) : ("neutral" as const) };
}

function RequestRow({
  request,
}: {
  readonly request: WalletPurchaseHistoryEntry;
}) {
  const dateFormat = useGet(numericDateFormat$);
  return (
    <RecordRow
      name={<span className="truncate">{request.merchantName}</span>}
      status={useRequestStatus(request.status)}
      date={
        <time dateTime={request.createdAt}>
          {dateFormat.format(new Date(request.createdAt))}
        </time>
      }
      amount={formatMinorUnits(request.amount, request.currency)}
    />
  );
}

function LinkRow({ transaction }: { readonly transaction: WalletTransaction }) {
  const dateFormat = useGet(utcNumericDateFormat$);
  return (
    <RecordRow
      name={<span className="truncate">{transaction.description}</span>}
      status={useLinkStatus(transaction.status)}
      date={
        <time dateTime={transaction.date}>
          {dateFormat.format(new Date(transaction.date))}
        </time>
      }
      amount={formatMinorUnits(transaction.amount, transaction.currency)}
    />
  );
}

function formatMinorUnits(amount: number, currency: string): string {
  // eslint-disable-next-line no-restricted-syntax -- 20261202: the currency comes from each transaction.
  const formatter = new Intl.NumberFormat(currentLocale(), {
    style: "currency",
    currency,
  });
  const fractionDigits = formatter.resolvedOptions().maximumFractionDigits;
  if (fractionDigits === undefined) {
    throw new Error("Currency formatting requires minor-unit precision");
  }
  return formatter.format(amount / 10 ** fractionDigits);
}

export function WalletTransactions() {
  const { t } = useTranslation();
  const transactions = useLastLoadable(walletTransactions$);
  const data = transactions.state === "hasData" ? transactions.data : null;
  const loading = transactions.state === "loading";
  const requests = data?.source === "requests";
  const title = requests
    ? t(($) => {
        return $.settings.wallet.transactions.requestsTitle;
      })
    : t(($) => {
        return $.settings.wallet.transactions.title;
      });
  return (
    <section aria-label={title} className="flex flex-col gap-3">
      <SettingsGroupHeading
        setting="wallet-transactions"
        title={title}
        description={
          requests
            ? t(($) => {
                return $.settings.wallet.transactions.requestsDescription;
              })
            : t(($) => {
                return $.settings.wallet.transactions.description;
              })
        }
      />
      {transactions.state === "hasError" ? (
        <div className={surfaceVariants({ className: "px-5 py-3.5" })}>
          <LoadErrorRow
            message={t(($) => {
              return $.settings.wallet.transactions.loadError;
            })}
          />
        </div>
      ) : !loading && !data?.transactions.length ? (
        <RecordTableState>
          {requests
            ? t(($) => {
                return $.settings.wallet.transactions.requestsEmpty;
              })
            : t(($) => {
                return $.settings.wallet.transactions.empty;
              })}
        </RecordTableState>
      ) : (
        <RecordTable
          label={title}
          recordLabel={t(($) => {
            return $.settings.wallet.transactions.merchant;
          })}
          loading={loading}
          loadingLabel={t(($) => {
            return $.settings.wallet.transactions.loading;
          })}
        >
          {data?.transactions.map((transaction) => {
            return "merchantName" in transaction ? (
              <RequestRow key={transaction.id} request={transaction} />
            ) : (
              <LinkRow key={transaction.id} transaction={transaction} />
            );
          })}
        </RecordTable>
      )}
    </section>
  );
}
