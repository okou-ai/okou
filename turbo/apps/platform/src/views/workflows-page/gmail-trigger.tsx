import { useGoogleRemediation } from "../okou-page/google-approval.tsx";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  enableGmailTrigger,
  gmailEnableTarget$,
  selectGmailEnable$,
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
  visible: boolean,
) {
  const { t } = useTranslation();
  const load = useLoadable(form.options$);
  const mounted = useSet(form.mount$);
  const id = useGet(form.selectedId$);
  const select = useSet(form.selectMailbox$);
  if (!visible) {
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
      ref={mounted}
      className="w-full min-w-0 space-y-2 rounded-xl border border-border bg-muted/30 px-3 py-3 text-sm"
      aria-busy={!data && !blocked}
    >
      <p className="font-medium">
        {t(($) => {
          return $.workflows.automations.gmail.mailbox;
        })}
      </p>
      {!data && !blocked ? (
        <div className="h-5 w-40 animate-pulse rounded bg-muted" />
      ) : null}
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
}: {
  readonly automationId: string;
}) {
  const { t } = useTranslation();
  const page = useGet(pageSignal$);
  const close = useSet(selectGmailEnable$);
  const [loading, save] = useLoadableSet(setWorkflowAutomationEnabled$);
  const busy = loading.state === "loading";
  const { field, action, selection } = useGmailMailbox(
    enableGmailTrigger,
    busy,
    true,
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
            return close(null);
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
}: {
  readonly automationId: string;
}) {
  const selected = useGet(gmailEnableTarget$);
  const google = useGoogleRemediation();
  return google && selected === automationId ? (
    <EnableGmailTrigger automationId={automationId} />
  ) : null;
}
