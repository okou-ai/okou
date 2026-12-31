import { useGoogleRemediation } from "../okou-page/google-approval.tsx";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, Skeleton } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import {
  enableGmailTrigger,
  gmailEnableTarget$,
  closeGmailEnable$,
  type GmailSelection,
  type GmailOptions,
} from "../../signals/workflows-page/gmail-trigger.ts";
import { setWorkflowAutomationEnabled$ } from "../../signals/workflows-page/workflows-signals.ts";

export function mailboxChoice(
  data: GmailOptions | null,
  id: string | null,
  failed: boolean,
) {
  const options = data?.mailboxes;
  const mailbox =
    options?.length === 1
      ? options[0]
      : options?.find((item) => {
          return item.id === id;
        });
  const connect = mailbox?.action === "add" || options?.length === 0;
  const reconnect = mailbox?.action === "reconnect";
  const blocked = failed || ((connect || reconnect) && !data?.oauth);
  const selection: GmailSelection | undefined =
    data && (mailbox || !options?.length) && !blocked
      ? { mailbox: mailbox ?? null, oauth: data.oauth }
      : undefined;
  return { options, mailbox, connect, reconnect, blocked, selection };
}

export function useGmailMailbox(
  form: typeof enableGmailTrigger,
  busy: boolean,
) {
  const { t } = useTranslation();
  const load = useLoadable(form.options$);
  const id = useGet(form.selectedId$);
  const select = useSet(form.selectMailbox$);
  if (load.state === "hasData" && load.data === null) {
    return {
      field: null,
      disabled: false,
      selection: undefined,
      action: undefined,
    };
  }
  const data = load.state === "hasData" ? load.data : null;
  const { options, mailbox, connect, reconnect, blocked, selection } =
    mailboxChoice(data, id, load.state === "hasError");
  const action =
    connect || reconnect
      ? t(($) => {
          return $.workflows.automations.gmail.authorize;
        })
      : undefined;
  const field = (
    <div
      className="w-full min-w-0 space-y-2 rounded-xl border border-border bg-muted/30 px-3 py-3 text-sm"
      aria-busy={!data && !blocked}
    >
      <p className="font-medium">
        {t(($) => {
          return $.workflows.automations.gmail.mailbox;
        })}
      </p>
      {!data && !blocked ? <Skeleton className="h-5 w-40 rounded" /> : null}
      {options?.map((item) => {
        return (
          <label
            key={item.id}
            className="flex min-w-0 items-center gap-2 break-all"
          >
            {options.length > 1 ? (
              <input
                type="radio"
                name="gmailTriggerMailbox"
                checked={mailbox?.id === item.id}
                disabled={busy}
                onChange={() => {
                  return select(item.id);
                }}
              />
            ) : null}
            {item.email}
          </label>
        );
      })}
      {blocked || connect || reconnect ? (
        <p className="text-muted-foreground" role="status">
          {blocked
            ? t(($) => {
                return $.workflows.automations.gmail.unavailable;
              })
            : reconnect
              ? t(($) => {
                  return $.workflows.automations.gmail.reconnect;
                })
              : t(($) => {
                  return $.workflows.automations.gmail.connect;
                })}
        </p>
      ) : null}
    </div>
  );
  return { field, action, selection, disabled: !selection };
}

function EnableGmailTrigger({
  automationId,
  surface = "detail",
}: {
  readonly surface?: string;
  readonly automationId: string;
}) {
  const { t } = useTranslation();
  const page = useViewSignal();
  const close = useSet(closeGmailEnable$);
  const [loading, save] = useLoadableSet(setWorkflowAutomationEnabled$);
  const busy = loading.state === "loading";
  const { field, action, selection } = useGmailMailbox(
    enableGmailTrigger,
    busy,
  );
  return (
    <div
      data-gmail-confirm=""
      className="col-span-full min-w-0 basis-full space-y-2"
    >
      {field}
      <div className="flex flex-wrap justify-end gap-2">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          onClick={() => {
            return close(surface);
          }}
        >
          {t(($) => {
            return $.workflows.automations.common.cancel;
          })}
        </Button>
        <Button
          type="button"
          size="sm"
          disabled={!selection || busy}
          onClick={() => {
            if (selection) {
              detach(
                save({ automationId, enabled: true, selection }, page),
                Reason.DomCallback,
              );
            }
          }}
        >
          {action ??
            t(($) => {
              return $.workflows.automations.gmail.confirmMailbox;
            })}
        </Button>
      </div>
    </div>
  );
}

export function GmailEnableCard({
  automationId,
  surface = "detail",
}: {
  readonly surface?: string;
  readonly automationId: string;
}) {
  const selected = useGet(gmailEnableTarget$);
  const google = useGoogleRemediation();
  return google &&
    selected?.automationId === automationId &&
    selected.surface === surface ? (
    <EnableGmailTrigger automationId={automationId} surface={surface} />
  ) : null;
}
