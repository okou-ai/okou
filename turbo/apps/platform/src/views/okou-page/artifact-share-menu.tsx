import {
  ViewLifetime,
  useViewSignal,
} from "@okouai/ui/components/ui/view-lifetime";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";
import type {
  ShareRecipientInput,
  ShareRecipientKey,
} from "../../signals/share-people.ts";
import { ShareAudienceChoices } from "./share-audience-choices.tsx";
import { SharePeople } from "./share-people.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import type { ReactNode } from "react";
// The shared `Radio` is the 16px circle meant to sit beside a label. Here the
// whole row is the control and the trailing check marks it, the way
// `DropdownMenu` and `Select` mark theirs, so the row composes `Radio.Root`
// directly and keeps Base UI's roving focus and arrow-key selection.
import { Radio as RadioPrimitive } from "@base-ui/react/radio";
import {
  Check,
  Globe,
  Link2,
  Loader2,
  LockKeyhole,
  Share2,
  Users,
} from "lucide-react";
import {
  Button,
  type ButtonProps,
  MENU_ROW_HEIGHT_CLASS,
  Popover,
  PopoverContent,
  PopoverTrigger,
  RadioGroup,
  Skeleton,
  cn,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import {
  getArtifactShareScope,
  type ArtifactShareSession,
  type ArtifactShareStatus,
} from "../../signals/artifact-sharing.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { copyAttachmentLinkToClipboard } from "./attachment-url.ts";

function ShareChoiceText({
  label,
  description,
  selected,
}: {
  readonly label: string;
  readonly description: string;
  readonly selected: boolean;
}) {
  return (
    <span className="flex min-w-0 flex-1 flex-col">
      <span className={cn("truncate", selected && "font-medium")}>{label}</span>
      <span className="truncate text-xs text-muted-foreground">
        {description}
      </span>
    </span>
  );
}

function SharePermissionChoices({
  selected,
  organizationName,
  saving,
  unavailable = false,
  onChange,
}: {
  readonly selected: ArtifactShareStatus["audience"] | undefined;
  readonly organizationName: string | null;
  readonly saving: boolean;
  readonly unavailable?: boolean;
  readonly onChange: (audience: ArtifactShareStatus["audience"]) => void;
}) {
  const { t } = useTranslation();
  const options = [
    {
      audience: "private",
      Icon: LockKeyhole,
      label: t(($) => {
        return $.artifacts.sharing.onlyMeOption;
      }),
      description: t(($) => {
        return $.artifacts.sharing.onlyMeDescription;
      }),
    },
    {
      audience: "organization",
      Icon: Users,
      // A failed permission read still knows the option exists, but not which
      // workspace it names, so the unnamed wording stands in for it.
      label:
        organizationName === null
          ? t(($) => {
              return $.artifacts.sharing.organizationOptionUnnamed;
            })
          : t(
              ($) => {
                return $.artifacts.sharing.organizationOption;
              },
              {
                organization: organizationName,
              },
            ),
      description: t(($) => {
        return $.artifacts.sharing.organizationDescription;
      }),
    },
    {
      audience: "public",
      Icon: Globe,
      label: t(($) => {
        return $.artifacts.sharing.publicOption;
      }),
      description: t(($) => {
        return $.artifacts.sharing.publicDescription;
      }),
    },
  ] as const;
  // No pending choice is confirmed yet. Keeping every option unchecked also
  // lets native pointer and arrow selection reaffirm the server baseline.
  return (
    <RadioGroup
      aria-label={t(($) => {
        return $.artifacts.sharing.accessLabel;
      })}
      disabled={unavailable}
      aria-busy={saving}
      value={saving ? null : (selected ?? null)}
      onValueChange={(value: string) => {
        return onChange(value as ArtifactShareStatus["audience"]);
      }}
    >
      {options.map(({ audience, Icon, label, description }) => {
        const isSelected = !saving && selected === audience;
        // The row names its audience by the label alone; the line beneath it
        // says what that audience can do, so it describes rather than names.
        return (
          <RadioPrimitive.Root
            key={audience}
            value={audience}
            nativeButton
            render={<button type="button" />}
            aria-busy={saving}
            aria-label={label}
            aria-description={description}
            className={cn(
              "flex w-full select-none items-start gap-2 rounded-lg px-2 text-left outline-none transition-colors",
              MENU_ROW_HEIGHT_CLASS,
              unavailable && "opacity-50",
              "hover:bg-state-hover",
              unavailable && "hover:bg-transparent",
            )}
          >
            <Icon size={16} className="mt-0.5 shrink-0 text-muted-foreground" />
            <ShareChoiceText
              label={label}
              description={description}
              selected={isSelected}
            />
            <span className="ml-auto mt-0.5 flex size-4 shrink-0 items-center justify-center">
              {isSelected && <Check size={16} aria-hidden="true" />}
            </span>
          </RadioPrimitive.Root>
        );
      })}
    </RadioGroup>
  );
}

/**
 * The menu's one action. Copying is repeatable and changes nothing, so it takes
 * the neutral button rather than the filled primary a commit such as Save
 * gets; filled, it outweighed the address the menu exists to show.
 *
 * A successful copy is confirmed on this button rather than in a toast;
 * `min-w-28` holds the button's width while its label swaps between the two,
 * and the status line carries the confirmation to screen readers, which a
 * changed button label does not reach.
 */
export function ShareCopyButton({
  copied,
  disabled,
  className,
  size = "sm",
  onCopy,
}: {
  readonly copied: boolean;
  readonly disabled: boolean;
  readonly className?: string;
  readonly size?: "sm" | "default";
  readonly onCopy: () => void;
}) {
  const { t } = useTranslation();
  const copiedLabel = t(($) => {
    return $.artifacts.sharing.copied;
  });
  return (
    <>
      <Button
        variant="neutral"
        size={size}
        className={cn("min-w-28", className)}
        disabled={disabled}
        onClick={() => {
          return onCopy();
        }}
      >
        {copied ? <Check size={16} /> : <Link2 size={16} />}
        {copied
          ? copiedLabel
          : t(($) => {
              return $.artifacts.sharing.copyLink;
            })}
      </Button>
      <span role="status" className="sr-only">
        {copied ? copiedLabel : ""}
      </span>
    </>
  );
}

/**
 * The copy action sits under a hairline that runs to the popover's edges
 * (`-mx-1.5` cancels the content's `p-1.5`), so it reads as the menu's footer
 * rather than a button left floating beside the last option.
 */
function ShareCopyFooter({ children }: { readonly children: ReactNode }) {
  return (
    <div className="-mx-1.5 mt-1.5 border-t border-t-gray-400 px-1.5 pt-1.5">
      {children}
    </div>
  );
}

function ShareMenuFooter({
  copy,
  peopleLayout,
}: {
  readonly copy: {
    readonly copied: boolean;
    readonly disabled: boolean;
    readonly onCopy: () => void;
  };
  readonly peopleLayout: boolean;
}) {
  if (peopleLayout) {
    // The people layout sits in the popover's default p-4, so its footer rule
    // runs edge to edge under the content.
    return (
      <div className="-mx-4 mt-4 border-t border-border px-4 pt-4">
        <ShareCopyButton {...copy} size="default" className="w-full" />
      </div>
    );
  }
  return (
    <ShareCopyFooter>
      <ShareCopyButton {...copy} className="w-full" />
    </ShareCopyFooter>
  );
}

export function ShareLoadError({ message }: { readonly message?: string }) {
  const { t } = useTranslation();
  return (
    <div className="mt-1.5 flex items-center justify-between gap-3 px-2 py-1">
      <span className="text-xs text-muted-foreground" role="status">
        {message ??
          t(($) => {
            return $.artifacts.sharing.loadFailed;
          })}
      </span>
    </div>
  );
}

function ShareSkeleton({
  showCopyButton = true,
}: {
  readonly showCopyButton?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.artifacts.sharing.loadingPermissions;
      })}
    >
      {[0, 1, 2].map((index) => {
        return (
          <div
            key={index}
            className={cn("flex items-start gap-2 px-2", MENU_ROW_HEIGHT_CLASS)}
          >
            <Skeleton className="mt-0.5 size-4 rounded" />
            <span className="flex flex-col gap-1.5 pt-0.5">
              <Skeleton className="h-4 w-40 rounded" />
              <Skeleton className="h-3 w-24 rounded" />
            </span>
          </div>
        );
      })}
      {showCopyButton && (
        <ShareCopyFooter>
          <Skeleton className="h-8 w-full rounded-lg" />
        </ShareCopyFooter>
      )}
    </div>
  );
}

export function ShareMenuContent({
  label,
  selected,
  organizationName,
  loading = false,
  saving = false,
  failed = false,
  unavailable = false,
  showPermissions = true,
  errorMessage,
  onChange,
  copy,
  permissions,
  className,
}: {
  readonly label: string;
  readonly selected: ArtifactShareStatus["audience"] | undefined;
  readonly organizationName: string | null;
  readonly loading?: boolean;
  readonly saving?: boolean;
  readonly failed?: boolean;
  readonly unavailable?: boolean;
  readonly showPermissions?: boolean;
  readonly errorMessage?: string | null;
  readonly onChange: (audience: ArtifactShareStatus["audience"]) => void;
  readonly permissions?: ReactNode;
  readonly className?: string;
  readonly copy?: {
    readonly copied: boolean;
    readonly disabled: boolean;
    readonly onCopy: () => void;
  };
}) {
  const { t } = useTranslation();
  return (
    <PopoverContent
      aria-label={label}
      align="end"
      className={cn("w-80 max-w-[calc(100vw-32px)] p-1.5", className)}
    >
      {showPermissions && !permissions && (
        <div
          aria-hidden="true"
          className="flex items-center gap-2 px-2 pb-1 pt-1 text-xs font-medium text-muted-foreground"
        >
          {t(($) => {
            return $.artifacts.sharing.accessLabel;
          })}
          {saving && <Loader2 size={14} className="animate-spin" />}
        </div>
      )}
      {loading ? (
        <ShareSkeleton showCopyButton={!!copy} />
      ) : (
        <>
          {showPermissions &&
            (permissions ?? (
              <SharePermissionChoices
                selected={failed ? undefined : selected}
                organizationName={failed ? null : organizationName}
                saving={saving}
                unavailable={failed || unavailable}
                onChange={onChange}
              />
            ))}
          {failed ? (
            <ShareLoadError />
          ) : (
            <>
              {errorMessage && <ShareLoadError message={errorMessage} />}
              {copy && (
                <ShareMenuFooter copy={copy} peopleLayout={!!permissions} />
              )}
            </>
          )}
        </>
      )}
    </PopoverContent>
  );
}

interface ShareButtonProps {
  readonly className?: string;
  readonly iconSize?: ButtonProps["iconSize"];
  readonly ariaLabel?: string;
}

export function ShareLinkButton({
  url,
  ...props
}: ShareButtonProps & { readonly url?: string }) {
  const signal = useViewSignal();
  return (
    <ShareIconButton
      {...props}
      onClick={
        url
          ? () => {
              detach(
                copyAttachmentLinkToClipboard(url, signal),
                Reason.DomCallback,
              );
            }
          : undefined
      }
    />
  );
}

export function ShareIconButton({
  className,
  iconSize,
  ariaLabel,
  onClick,
}: ShareButtonProps & { readonly onClick?: () => void }) {
  const { t } = useTranslation();
  return (
    <Button
      variant="quiet"
      size="icon-sm"
      iconSize={iconSize}
      className={className}
      disabled={!onClick}
      onClick={onClick}
      aria-label={
        ariaLabel ??
        t(($) => {
          return $.artifacts.actions.share;
        })
      }
    >
      <Share2 />
    </Button>
  );
}

function ArtifactPeoplePermissions({
  session,
  busy,
  failed,
  saving,
  unavailable,
  onChange,
  onShare,
  onRemove,
}: {
  readonly session: ArtifactShareSession;
  readonly busy: boolean;
  readonly failed: boolean;
  readonly saving: boolean;
  readonly unavailable: boolean;
  readonly onChange: (
    audience: ArtifactShareStatus["audience"],
    role?: ArtifactShareRole,
  ) => void;
  readonly onShare: (email: string | ShareRecipientInput) => void;
  readonly onRemove: (id: ShareRecipientKey) => void;
}) {
  const details = useLastResolved(session.details$);
  const pending = useGet(session.pendingAudience$);
  return (
    <ShareAudienceChoices
      role={details?.status?.audienceRole}
      selected={details?.audience}
      pending={pending}
      organizationName={details?.status?.organization.name ?? null}
      saving={saving}
      unavailable={unavailable}
      onChange={onChange}
    >
      <SharePeople
        session={session}
        roles={!!details?.status?.audienceRole}
        workspaceEditors={
          details?.audience === "organization" &&
          details?.status?.audienceRole === "editor"
        }
        busy={busy}
        failed={failed}
        onShare={onShare}
        onRemove={onRemove}
      />
    </ShareAudienceChoices>
  );
}

function useArtifactPeopleOperations(session: ArtifactShareSession) {
  const [sharing, share] = useLoadableSet(session.people.share$);
  const [removing, remove] = useLoadableSet(session.people.remove$);
  const signal = useViewSignal();
  return {
    busy: sharing.state === "loading" || removing.state === "loading",
    failed: sharing.state === "hasError" || removing.state === "hasError",
    onShare: (email: string | ShareRecipientInput) => {
      detach(share(email, signal), Reason.DomCallback);
    },
    onRemove: (id: ShareRecipientKey) => {
      detach(remove(id, signal), Reason.DomCallback);
    },
  };
}

function ShareSessionMenu({
  session,
  className,
  iconSize,
  ariaLabel,
  onOpenChange,
}: ShareButtonProps & {
  readonly session: ArtifactShareSession;
  readonly onOpenChange?: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  // Subscribing as soon as the preview mounts preloads permissions before Share.
  const loadable = useLoadable(session.details$);
  const details = useLastResolved(session.details$);
  const [audienceOperation, change] = useLoadableSet(session.change$);
  const people = useArtifactPeopleOperations(session);
  const isFile = details?.target.kind === "file";
  const requestedOpen = useGet(session.open$);
  const signal = useViewSignal();
  const open = useSet(session.show$);
  const close = useSet(session.close$);
  const copy = useSet(session.copy$);
  const copiedUrl = useGet(session.copiedUrl$);
  const title = t(($) => {
    return $.artifacts.actions.share;
  });
  if (loadable.state === "hasData" && !loadable.data?.status) {
    return (
      <ShareLinkButton
        ariaLabel={ariaLabel ?? title}
        className={className}
        iconSize={iconSize}
        url={loadable.data?.copyUrl}
      />
    );
  }
  const failed = loadable.state === "hasError";
  const loading = !details && loadable.state === "loading";
  return (
    <Popover
      open={requestedOpen}
      onOpenChange={(next, details) => {
        if (people.busy) {
          details.cancel();
          return;
        }
        if (next) {
          open();
        } else {
          close();
        }
        onOpenChange?.(next);
      }}
    >
      <PopoverTrigger
        aria-label={ariaLabel ?? title}
        disabled={loading}
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            iconSize={iconSize}
            highlightWhenOpen
            className={className}
          />
        }
      >
        <Share2 />
      </PopoverTrigger>

      <ShareMenuContent
        className={isFile ? "w-100 p-4" : undefined}
        permissions={
          isFile ? (
            <ArtifactPeoplePermissions
              session={session}
              {...people}
              saving={audienceOperation.state === "loading"}
              unavailable={failed}
              onChange={(audience, role) => {
                detach(
                  change(
                    role ? { visibility: audience, role } : audience,
                    signal,
                  ),
                  Reason.DomCallback,
                );
              }}
            />
          ) : undefined
        }
        label={title}
        selected={details?.audience}
        organizationName={details?.status?.organization.name ?? null}
        loading={loading}
        saving={audienceOperation.state === "loading"}
        failed={failed}
        onChange={(audience) => {
          detach(change(audience, signal), Reason.DomCallback);
        }}
        copy={{
          copied: !!details?.status && copiedUrl === details.copyUrl,
          disabled: !details?.status,
          onCopy: () => {
            if (details?.status) {
              detach(copy(details.copyUrl, signal), Reason.DomCallback);
            }
          },
        }}
      />
    </Popover>
  );
}

interface ArtifactShareMenuProps extends ShareButtonProps {
  readonly url: string;
  readonly surface: "dialog" | "sidebar" | "viewer" | "hover-card";
  readonly copyUrl?: string;
  readonly onOpenChange?: (open: boolean) => void;
}

export function ArtifactShareMenu({
  url,
  surface,
  copyUrl,
  ...buttonProps
}: ArtifactShareMenuProps) {
  const scope = getArtifactShareScope(surface);
  const view = useGet(scope.view$);
  return (
    <span className="inline-flex">
      {view?.source.url === url && view.source.copyUrl === copyUrl ? (
        <ViewLifetime
          value={view.signal}
          key={JSON.stringify([
            url,
            copyUrl,
            view.source.artifactId,
            view.source.fileId,
          ])}
        >
          <ShareSessionMenu session={scope.session} {...buttonProps} />
        </ViewLifetime>
      ) : (
        <ShareIconButton {...buttonProps} />
      )}
    </span>
  );
}
