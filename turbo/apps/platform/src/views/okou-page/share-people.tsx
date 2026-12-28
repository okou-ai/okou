import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { ShareRoleSelect } from "./share-role-select.tsx";
import type {
  ShareRecipientInput,
  ShareRecipientKey,
  createSharePeopleSignals,
} from "../../signals/share-people.ts";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Loader2, UserRound, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ArtifactShareAccount } from "@okouai/api-contracts/contracts/artifact-access";
import {
  Button,
  Combobox,
  ComboboxContent,
  ComboboxInputGroup,
  CommandInput,
  CommandItem,
  CommandList,
  Skeleton,
  cn,
} from "@okouai/ui";
import { currentUserInfo$ } from "../../signals/auth.ts";
import { detach, Reason } from "../../signals/utils.ts";

interface PeopleProps {
  readonly session: {
    readonly people: ReturnType<typeof createSharePeopleSignals>;
    readonly peopleInputId: string;
  };
  readonly busy: boolean;
  readonly failed: boolean;
  readonly roles?: boolean;
  readonly workspaceEditors?: boolean;
  readonly onShare: (recipient: string | ShareRecipientInput) => void;
  readonly onRemove: (recipient: ShareRecipientKey) => void;
}

function PersonMark({ className }: { readonly className?: string }) {
  return (
    <span
      aria-hidden="true"
      className={cn(
        "flex size-8 shrink-0 items-center justify-center rounded-full bg-nested-fill text-muted-foreground",
        className,
      )}
    >
      <UserRound size={16} />
    </span>
  );
}

function AccountSuggestions({
  accounts,
  loading,
  failed,
  busy,
}: {
  readonly accounts: readonly ArtifactShareAccount[] | undefined;
  readonly loading: boolean;
  readonly failed: boolean;
  readonly busy: boolean;
}) {
  const { t } = useTranslation();
  return (
    <CommandList
      className="max-h-48"
      aria-label={t(($) => {
        return $.artifacts.people.accounts;
      })}
    >
      {failed ? (
        <p className="px-2 py-2 text-xs text-muted-foreground" role="alert">
          {t(($) => {
            return $.artifacts.people.searchUnavailable;
          })}
        </p>
      ) : loading ? (
        <div
          className="flex items-center gap-2 px-2 py-3 text-xs text-muted-foreground"
          role="status"
        >
          <Loader2 size={14} className="animate-spin" />
          {t(($) => {
            return $.artifacts.people.searching;
          })}
        </div>
      ) : accounts && accounts.length > 0 ? (
        accounts.map((account) => {
          return (
            <CommandItem
              key={account.userId}
              value={account.email}
              disabled={busy}
              className="px-2 py-2"
            >
              <PersonMark className="mr-2" />
              <span className="min-w-0 flex-1">
                {account.name && (
                  <span className="block truncate text-sm">{account.name}</span>
                )}
                <span className="block truncate text-xs text-muted-foreground">
                  {account.email}
                </span>
              </span>
            </CommandItem>
          );
        })
      ) : accounts ? (
        <p className="px-2 py-2 text-xs text-muted-foreground">
          {t(($) => {
            return $.artifacts.people.noAccounts;
          })}
        </p>
      ) : null}
    </CommandList>
  );
}

function AccountSearch({
  session,
  busy,
  roles,
}: Pick<PeopleProps, "session" | "busy" | "roles">) {
  const { t } = useTranslation();
  const open = useGet(session.people.searchOpen$);
  const setOpen = useSet(session.people.setSearchOpen$);
  const input = useGet(session.people.input$);
  const valid = useGet(session.people.validEmail$);
  const role = useGet(session.people.inviteRole$);
  const chooseRole = useSet(session.people.chooseInviteRole$);
  const [accounts, change] = useLoadableSet(session.people.change$);
  const signal = useViewSignal();
  const choose = (value: string) => {
    detach(
      change({ value, suggestOnFocus: !!roles }, signal),
      Reason.DomCallback,
    );
  };
  return (
    <>
      <Combobox
        value={input}
        filter={null}
        open={
          open &&
          (input.trim().length >= 2 || (!!roles && !input.trim())) &&
          !busy
        }
        onOpenChange={(next, { reason }) => {
          // A value change already owns its request, including the loadable.
          if (next && reason !== "input-change" && roles && !input.trim()) {
            detach(
              change(
                { open: true, value: input, suggestOnFocus: true },
                signal,
              ),
              Reason.DomCallback,
            );
            return;
          }
          setOpen(next);
        }}
        openOnInputClick
        onValueChange={(value) => {
          choose(value);
        }}
      >
        <div className="flex items-center gap-2">
          <ComboboxInputGroup className="min-w-0 flex-1">
            <CommandInput
              wrapperClassName="min-w-0 flex-1"
              id={session.peopleInputId}
              aria-label={t(($) => {
                return $.artifacts.people.label;
              })}
              placeholder={t(($) => {
                return $.artifacts.people.placeholder;
              })}
              maxLength={254}
              disabled={busy}
              autoComplete="off"
              suffix={
                roles ? (
                  <ShareRoleSelect
                    value={role}
                    label={t(($) => {
                      return $.artifacts.people.inviteRole;
                    })}
                    disabled={busy}
                    onChange={chooseRole}
                  />
                ) : undefined
              }
            />
          </ComboboxInputGroup>
          {/* Matches the field's h-9; the primary fill is kept for the
              moment there is an address to commit. */}
          <Button
            type="submit"
            variant={valid ? "default" : "neutral"}
            disabled={!valid || busy}
            aria-busy={busy}
          >
            {busy && <Loader2 size={14} className="animate-spin" />}
            {t(($) => {
              return $.artifacts.people.share;
            })}
          </Button>
        </div>
        <ComboboxContent>
          <AccountSuggestions
            accounts={accounts.state === "hasData" ? accounts.data : undefined}
            loading={accounts.state === "loading"}
            failed={accounts.state === "hasError"}
            busy={busy}
          />
        </ComboboxContent>
      </Combobox>
    </>
  );
}

function OwnerRow() {
  const { t } = useTranslation();
  const owner = useLastResolved(currentUserInfo$);
  if (!owner) {
    return null;
  }
  const email = owner.primaryEmailAddress?.emailAddress ?? null;
  const name = owner.fullName || email;
  return (
    <li className="flex min-h-11 items-center gap-3 py-1.5">
      <PersonMark />
      <span className="min-w-0 flex-1">
        {name && (
          <span className="block truncate text-sm">
            {t(
              ($) => {
                return $.artifacts.people.you;
              },
              { name },
            )}
          </span>
        )}
        {email && email !== name && (
          <span className="block truncate text-xs text-muted-foreground">
            {email}
          </span>
        )}
      </span>
      <span className="shrink-0 text-xs text-muted-foreground">
        {t(($) => {
          return $.artifacts.people.owner;
        })}
      </span>
    </li>
  );
}

/**
 * The owner leads the list, as in every comparable share dialog, so an
 * artifact nobody else can open still shows who has access rather than an
 * empty-state sentence.
 */
function PeopleList({
  session,
  busy,
  onRemove,
  roles,
  onShare,
  workspaceEditors,
}: Pick<
  PeopleProps,
  "session" | "busy" | "onRemove" | "roles" | "onShare" | "workspaceEditors"
>) {
  const { t } = useTranslation();
  const shares = useLoadable(session.people.shares$);
  const current = useLastResolved(session.people.shares$);
  if (shares.state === "hasError") {
    return (
      <p role="alert" className="mt-2 text-sm text-destructive">
        {t(($) => {
          return $.artifacts.sharing.loadFailed;
        })}
      </p>
    );
  }
  if (shares.state === "loading" && !current) {
    return roles ? null : <Skeleton className="mt-2 h-11 w-full rounded-lg" />;
  }
  if (!current || (roles && current.length === 0)) {
    return null;
  }
  return (
    <ul
      className="mt-2 max-h-44 overflow-y-auto"
      aria-label={t(($) => {
        return $.artifacts.people.viewers;
      })}
    >
      {!roles && <OwnerRow />}
      {current.map((share) => {
        const pending = "invitationId" in share;
        const recipient = pending
          ? { invitationId: share.invitationId }
          : { userId: share.userId };
        const key = pending ? share.invitationId : share.userId;
        const name = "name" in share ? share.name : null;
        const remove = pending
          ? { invitationId: share.invitationId }
          : share.userId;
        return (
          <li key={key} className="flex min-h-11 items-center gap-3 py-1.5">
            <PersonMark />
            <span className="min-w-0 flex-1">
              {name && name !== share.email && (
                <span className="block truncate text-sm">{name}</span>
              )}
              <span
                className={cn(
                  "block truncate",
                  name && name !== share.email
                    ? "text-xs text-muted-foreground"
                    : "text-sm",
                )}
              >
                {share.email}
              </span>
              {pending && (
                <span className="block text-xs text-muted-foreground">
                  {t(($) => {
                    return $.artifacts.people.pendingInvitation;
                  })}
                </span>
              )}
              {!pending &&
                workspaceEditors &&
                share.hasWorkspaceEditorAccess &&
                share.role === "viewer" && (
                  <span className="block text-xs text-muted-foreground">
                    {t(($) => {
                      return $.artifacts.people.workspaceInherited;
                    })}
                  </span>
                )}
            </span>
            {roles && (
              <ShareRoleSelect
                value={share.role}
                label={share.email}
                disabled={busy}
                className="-mr-1.5"
                onRemove={() => {
                  return onRemove(remove);
                }}
                onChange={(role) => {
                  return onShare({ ...recipient, role });
                }}
              />
            )}
            {!roles && (
              <Button
                type="button"
                size="icon-xs"
                variant="quiet"
                className="-mr-1.5"
                disabled={busy}
                aria-label={t(
                  ($) => {
                    return $.artifacts.people.remove;
                  },
                  { email: share.email },
                )}
                onClick={() => {
                  onRemove(remove);
                }}
              >
                <X size={14} />
              </Button>
            )}
          </li>
        );
      })}
    </ul>
  );
}

export function SharePeople({
  session,
  busy,
  failed,
  roles,
  workspaceEditors,
  onShare,
  onRemove,
}: PeopleProps) {
  const { t } = useTranslation();
  const valid = useGet(session.people.validEmail$);
  const email = useGet(session.people.input$);
  return (
    <div>
      <form
        onSubmit={(event) => {
          // This form submits an invitation without navigating the preview.
          event.preventDefault();
          if (valid && !busy) {
            onShare(email);
          }
        }}
      >
        <label className="sr-only" htmlFor={session.peopleInputId}>
          {t(($) => {
            return $.artifacts.people.label;
          })}
        </label>
        <AccountSearch session={session} busy={busy} roles={roles} />
      </form>
      {failed && (
        <p className="mt-2 text-xs text-muted-foreground" role="alert">
          {t(($) => {
            return $.artifacts.people.updateUnavailable;
          })}
        </p>
      )}
      <PeopleList
        workspaceEditors={workspaceEditors}
        session={session}
        busy={busy}
        roles={roles}
        onShare={onShare}
        onRemove={onRemove}
      />
    </div>
  );
}
