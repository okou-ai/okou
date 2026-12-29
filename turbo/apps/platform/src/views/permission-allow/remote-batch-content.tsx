import { DeviceAccessExpiry } from "../okou-page/device-access-expiry.tsx";
import type { ReactNode } from "react";
import { useCardReceiptLabel } from "../okou-page/use-card-receipt.ts";
import { numericDateTimeFormat$ } from "../../signals/locale-formatters.ts";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  DialogClose,
} from "@okouai/ui";
import { Laptop, Smartphone } from "lucide-react";
import type { RemoteBatchSignals } from "../../signals/chat-page/remote-batch.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { serviceLabel } from "../okou-page/remote-service-permissions.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardFacts,
} from "../okou-page/components/chat-action-card.tsx";
import { GrantDurationSelect } from "../components/permission-grant-duration-select.tsx";

function useDecisionLabel(decision: "approved" | "denied" | "pending" | null) {
  const { t } = useTranslation();
  if (decision === "denied") {
    return t(($) => {
      return $.chat.permissions.denied;
    });
  }
  if (decision === "approved") {
    return t(($) => {
      return $.authorization.permissionBatch.allowed;
    });
  }
  return null;
}

function useBatchReview(signals: RemoteBatchSignals) {
  const { t } = useTranslation();
  const dateTime = useGet(numericDateTimeFormat$);
  const preview = useGet(signals.preview$);
  function deadline(time: number) {
    return t(
      ($) => {
        return $.auditHistory.detail.expiresAt;
      },
      { date: dateTime.format(time) },
    );
  }
  const status = useLoadable(signals.status$);
  const value = useGet(signals.duration$);
  const choose = useSet(signals.selectDuration$);
  const continued = useGet(signals.continued$);
  const chatReceipt = useCardReceiptLabel(useGet(signals.receiptStatus$));
  const decision = useGet(signals.decision$);
  const receipt = useDecisionLabel(decision) ?? chatReceipt;
  const saved = useGet(signals.saved$);
  const data = status.state === "hasData" ? status.data : null;
  const ids = [
    ...new Set(
      signals.batch.rows.map((row) => {
        return row.deviceId;
      }),
    ),
  ];
  const summary =
    receipt ??
    (status.state === "loading"
      ? t(($) => {
          return $.authorization.permissionBatch.loading;
        })
      : !data?.valid
        ? t(($) => {
            return $.remoteDevices.unavailable;
          })
        : continued
          ? t(($) => {
              return $.authorization.permissionBatch.continuedShort;
            })
          : data.pending
            ? t(
                ($) => {
                  return $.authorization.permissionBatch.pending;
                },
                {
                  count: data.pending,
                },
              )
            : t(($) => {
                return $.authorization.permissionBatch.allowed;
              }));
  const ready =
    !receipt && !continued && data?.valid && data.pending > 0 && !saved;
  const resume =
    !receipt && !continued && data?.valid && !data.pending && saved;
  const eligible = data?.durations.includes(value);
  return {
    data,
    ids,
    deadline,
    ready,
    resume,
    receipt,
    decision,
    summary,
    saved,
    preview,
    value,
    choose,
    eligible,
  };
}

type BatchReview = ReturnType<typeof useBatchReview>;

function DeviceList({ review }: { review: BatchReview }) {
  const { t } = useTranslation();
  const { data, ids, deadline } = review;
  return (
    <>
      {" "}
      {data &&
        ids.map((id) => {
          const entries = data.rows.filter((row) => {
            return row.item.deviceId === id;
          });
          const device = entries[0]?.device;
          return (
            <section key={id} className="rounded-xl border border-border">
              <h3 className="flex items-center gap-2 rounded-t-xl bg-muted/30 px-4 py-3 font-medium">
                {device?.connections[0]?.kind === "android" ? (
                  <Smartphone size={18} aria-hidden />
                ) : (
                  <Laptop size={18} aria-hidden />
                )}
                <span className="truncate mac-window:select-text">
                  {device?.displayName ??
                    t(($) => {
                      return $.remoteDevices.unavailable;
                    })}
                </span>
              </h3>
              {entries.map(({ item, valid, allowed, expiresAt }) => {
                return (
                  <div
                    key={item.service}
                    className="border-t border-border px-4 py-3"
                  >
                    <div className="font-medium mac-window:select-text">
                      {item.operations.map(serviceLabel).join(" · ")}
                    </div>
                    <p className="mt-1 whitespace-pre-wrap text-muted-foreground wrap-anywhere mac-window:select-text">
                      {item.reason}
                    </p>
                    {!valid ? (
                      <p role="alert" className="text-destructive">
                        {t(($) => {
                          return $.remoteDevices.unavailable;
                        })}
                      </p>
                    ) : allowed ? (
                      <p>
                        {t(($) => {
                          return $.authorization.permissionBatch.allowed;
                        })}
                        {expiresAt && " · " + deadline(expiresAt)}
                      </p>
                    ) : null}
                  </div>
                );
              })}
            </section>
          );
        })}
    </>
  );
}

export function RemoteBatchContent({
  signals,
  href,
}: {
  signals: RemoteBatchSignals;
  href?: string;
}) {
  const { t } = useTranslation();
  const review = useBatchReview(signals);
  const { ready, resume, receipt, summary, saved, eligible, data } = review;
  const signal = useGet(pageSignal$);
  const [submission, submitDecision] = useLoadableSet(signals.confirm$);
  const busy = submission.state === "loading";
  const title = t(($) => {
    return $.remoteDevices.approval;
  });
  const details = (
    <div className="flex min-w-0 w-full flex-col gap-4 text-sm">
      <DeviceAccessExpiry />
      <DeviceList review={review} />
      <BatchDuration review={review} busy={busy} />
      {!receipt && submission.state === "hasError" && (
        <p role="alert" className="text-destructive">
          {saved
            ? t(($) => {
                return $.remoteDevices.continuationFailed;
              })
            : t(($) => {
                return $.remoteDevices.saveFailed;
              })}
        </p>
      )}
      {!ready && !resume && <p role="status">{summary}</p>}
      <div className="flex flex-wrap items-center justify-end gap-2">
        {href && (
          <>
            <a
              className="mr-auto underline"
              href={href}
              target="_blank"
              rel="noreferrer"
            >
              {t(($) => {
                return $.authorization.permissionBatch.details;
              })}
            </a>
            <DialogClose render={<Button variant="quiet" disabled={busy} />}>
              {t(($) => {
                return $.settings.shared.close;
              })}
            </DialogClose>
          </>
        )}
        {review.decision === "pending" && (
          <Button
            variant="quiet"
            disabled={busy}
            onClick={() => {
              detach(submitDecision("deny", signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.chat.permissions.deny;
            })}
          </Button>
        )}
        {data && (ready || resume) && (
          <Button
            disabled={busy || (!resume && !eligible)}
            pending={busy}
            onClick={() => {
              detach(submitDecision("approve", signal), Reason.DomCallback);
            }}
          >
            {resume
              ? t(($) => {
                  return $.remoteDevices.continueTask;
                })
              : t(
                  ($) => {
                    return $.authorization.permissionBatch.allowAll;
                  },
                  {
                    count: data.pending,
                  },
                )}
          </Button>
        )}
      </div>
    </div>
  );
  if (!href) {
    return (
      <>
        <h1 className="text-lg font-medium">{title}</h1>
        {details}
      </>
    );
  }
  return (
    <RemoteBatchCard review={review} title={title}>
      {details}
    </RemoteBatchCard>
  );
}

function RemoteBatchCard({
  review,
  title,
  children,
}: {
  readonly review: BatchReview;
  readonly title: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const { ready, summary, data, ids } = review;
  const allAndroid = Boolean(
    data &&
    data.rows.length > 0 &&
    data.rows.every((row) => {
      return row.device?.connections[0]?.kind === "android";
    }),
  );
  return (
    <ChatActionCard>
      <ChatActionCardBody
        icon={
          allAndroid ? (
            <Smartphone size={22} aria-hidden />
          ) : (
            <Laptop size={22} aria-hidden />
          )
        }
        title={t(($) => {
          return $.remoteDevices.batchTitle;
        })}
        description={
          <ChatActionCardFacts
            facts={[
              t(
                ($) => {
                  return $.remoteDevices.batchDevices;
                },
                { count: ids.length },
              ),
              summary,
            ]}
          />
        }
      >
        <Dialog>
          <DialogTrigger
            disabled={!data}
            render={<Button variant="neutral" className="shrink-0 px-3" />}
          >
            {ready
              ? t(($) => {
                  return $.authorization.permissionBatch.review;
                })
              : t(($) => {
                  return $.authorization.permissionBatch.details;
                })}
          </DialogTrigger>
          <DialogContent maxWidth={640}>
            <DialogHeader>
              <DialogTitle>{title}</DialogTitle>
            </DialogHeader>
            {children}
          </DialogContent>
        </Dialog>
      </ChatActionCardBody>
    </ChatActionCard>
  );
}

function BatchDuration({
  review,
  busy,
}: {
  review: BatchReview;
  busy: boolean;
}) {
  const { t } = useTranslation();
  const { ready, data, value, choose, eligible, preview, deadline } = review;
  if (!data || !ready) {
    return null;
  }
  return (
    <>
      <div className="flex items-center justify-between gap-2">
        <span>
          {t(($) => {
            return $.authorization.permission.duration;
          })}
        </span>
        <GrantDurationSelect
          value={value}
          options={data.durations}
          onValueChange={choose}
          disabled={busy}
          ariaLabel={t(($) => {
            return $.authorization.permission.durationLabel;
          })}
        />
      </div>
      <p aria-live="polite" className="text-xs text-muted-foreground">
        {eligible && preview !== null && deadline(preview) + " · "}
        {t(($) => {
          return $.remoteDevices.batchScope;
        })}
      </p>
      {!eligible && (
        <p role="alert">
          {t(($) => {
            return $.authorization.permission.errors.updateFailed;
          })}
        </p>
      )}
    </>
  );
}
