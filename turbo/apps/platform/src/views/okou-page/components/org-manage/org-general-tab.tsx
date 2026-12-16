import { useLoadable, useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../../../signals/external/feature-switch.ts";
import { computerAccessDurationSchema } from "@okouai/api-contracts/validators/computer-access";
import { computerDurationLabel } from "../../../computer-access-duration.ts";
import { ChevronDown, LockKeyhole, Upload } from "lucide-react";
import {
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  Input,
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import { Switch } from "@okouai/ui/components/ui/switch";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import { toast } from "@okouai/ui/components/ui/sonner";
import type { OrgResponse } from "@okouai/api-contracts/contracts/orgs";
import { i18n } from "../../../../i18n/index.ts";
import { org$, isOrgAdmin$ } from "../../../../signals/org.ts";
import { detach, onDomEventFn, Reason } from "../../../../signals/utils.ts";
import {
  openSettingsBillingPlans$,
  settingsDialogSignal$,
} from "../../../../signals/okou-page/settings/settings-dialog.ts";
import {
  clearPendingLogo$,
  profileName$,
  setProfileName$,
  pendingLogoFile$,
  pendingLogoPreview$,
  setPendingLogo$,
  deleteConfirm$,
  setDeleteConfirm$,
  resetDeleteConfirm$,
  saveOrgProfile$,
  setOrgReverification$,
  setComputerAccessLimit$,
  leaveOrg$,
  deleteOrg$,
  WORKSPACE_DELETE_CONFIRMATION,
} from "../../../../signals/okou-page/settings/workspace-settings-state.ts";
import { DefaultWorkspaceLogo } from "../../../components/avatar.tsx";
import { readImageDimensions } from "./read-image-dimensions.ts";
import { profileLogoUrl$ } from "../../../../signals/okou-page/settings/workspace-logo.ts";

const MIN_LOGO_DIMENSION = 100;
const MAX_LOGO_DIMENSION = 4096;

/**
 * What the logo control shows: the uploaded logo, the workspace's default
 * mark once the read has confirmed there is none, or an empty face while the
 * read is pending or has failed — a default shown then could be the wrong one.
 */
function ProfileLogoFace({
  orgId,
  name,
  logoUrl,
  loading,
  failed,
  loadingLabel,
}: {
  orgId: string;
  name: string;
  logoUrl: string | null;
  loading: boolean;
  failed: boolean;
  loadingLabel: string;
}) {
  if (logoUrl) {
    return (
      <img src={logoUrl} alt={name} className="h-full w-full object-cover" />
    );
  }
  if (!loading && !failed) {
    return <DefaultWorkspaceLogo id={orgId} name={name} size="md+" />;
  }
  return (
    <span
      role={loading ? "status" : undefined}
      aria-label={loading ? loadingLabel : undefined}
      className={cn(
        "block h-full w-full bg-muted/50",
        loading && "animate-pulse",
      )}
    />
  );
}

function validateLogoDimensions(
  dimensions: { width: number; height: number } | null,
): string | null {
  if (!dimensions) {
    return i18n.t(($) => {
      return $.settings.workspace.validation.imageUnreadable;
    });
  }
  const { width, height } = dimensions;
  if (width < MIN_LOGO_DIMENSION || height < MIN_LOGO_DIMENSION) {
    return i18n.t(
      ($) => {
        return $.settings.workspace.validation.logoTooSmall;
      },
      { width, height, minimum: MIN_LOGO_DIMENSION },
    );
  }
  if (width > MAX_LOGO_DIMENSION || height > MAX_LOGO_DIMENSION) {
    return i18n.t(
      ($) => {
        return $.settings.workspace.validation.logoTooLarge;
      },
      { width, height, maximum: MAX_LOGO_DIMENSION },
    );
  }
  return null;
}

function SettingsCardRow({
  title,
  description,
  descriptionRole,
  control,
}: {
  readonly title: string;
  readonly description: string;
  readonly descriptionRole?: "alert";
  readonly control: ReactNode;
}) {
  return (
    <div className="flex items-center justify-between gap-4 px-5 py-4">
      <div className="min-w-0">
        <p className="text-sm font-medium text-foreground">{title}</p>
        <p
          role={descriptionRole}
          className="text-[13px] text-muted-foreground mt-0.5"
        >
          {description}
        </p>
      </div>
      {control}
    </div>
  );
}

function ProfileLogoRow({
  org,
  isAdmin,
}: {
  org: OrgResponse;
  isAdmin: boolean;
}) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.settings.workspace.profile.logo;
    },
    { returnObjects: true },
  );
  const logoLoadable = useLoadable(profileLogoUrl$);
  const logoUrl = logoLoadable.state === "hasData" ? logoLoadable.data : null;
  const pendingLogoPreview = useGet(pendingLogoPreview$);
  const setPendingLogo = useSet(setPendingLogo$);
  const modalSignal = useGet(settingsDialogSignal$);
  const logoFailed = logoLoadable.state === "hasError" && !pendingLogoPreview;

  const handleFileSelect = async (file: File) => {
    if (!modalSignal) {
      return;
    }
    const dimensions = await readImageDimensions(file, modalSignal);
    modalSignal.throwIfAborted();
    const error = validateLogoDimensions(dimensions);
    if (error) {
      toast.error(error);
      return;
    }
    setPendingLogo(file, modalSignal);
  };

  return (
    <SettingsCardRow
      title={labels.title}
      description={logoFailed ? labels.loadError : labels.description}
      descriptionRole={logoFailed ? "alert" : undefined}
      control={
        <label
          className={cn(
            buttonVariants({ variant: "quiet", size: "icon" }),
            "group relative h-9 w-9 shrink-0 overflow-hidden has-[:disabled]:pointer-events-none has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-ring has-[:focus-visible]:ring-offset-2",
          )}
        >
          <input
            type="file"
            aria-label={labels.upload}
            accept="image/png,image/jpeg,image/gif,image/webp"
            className="sr-only"
            disabled={!isAdmin}
            onChange={(e) => {
              const file = e.target.files?.[0];
              if (file) {
                detach(handleFileSelect(file), Reason.DomCallback);
              }
              e.target.value = "";
            }}
          />
          <ProfileLogoFace
            orgId={org.id}
            name={org.name || labels.fallbackAlt}
            logoUrl={pendingLogoPreview ?? logoUrl}
            loading={logoLoadable.state === "loading"}
            failed={logoFailed}
            loadingLabel={labels.loading}
          />
          {isAdmin && (
            <span className="absolute inset-0 flex items-center justify-center bg-black/40 opacity-0 group-hover:opacity-100 group-has-[:focus-visible]:opacity-100">
              <Upload size={14} className="text-white" />
            </span>
          )}
        </label>
      }
    />
  );
}

function ProfileSection({
  org,
  isAdmin,
}: {
  org: OrgResponse;
  isAdmin: boolean;
}) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.settings.workspace.profile;
    },
    { returnObjects: true },
  );
  const name = useGet(profileName$);
  const setName = useSet(setProfileName$);
  const [saveLoadable, saveProfile] = useLoadableSet(saveOrgProfile$);
  const saving = saveLoadable.state === "loading";
  const pendingLogoFile = useGet(pendingLogoFile$);
  const clearPendingLogo = useSet(clearPendingLogo$);
  const modalSignal = useGet(settingsDialogSignal$);
  const hasChanges = name !== (org.name ?? "") || !!pendingLogoFile;

  return (
    <section className="flex flex-col gap-3">
      <h3 className="text-sm font-medium text-foreground">
        {labels.sectionTitle}
      </h3>
      <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
        <ProfileLogoRow org={org} isAdmin={isAdmin} />
        <div className="h-0 border-t border-t-gray-400 mx-5" />
        <SettingsCardRow
          title={labels.name.title}
          description={labels.name.description}
          control={
            isAdmin ? (
              <Input
                id="org-name"
                value={name}
                onChange={(e) => {
                  return setName(e.target.value);
                }}
                placeholder={labels.name.placeholder}
                className="w-[220px] shrink-0"
              />
            ) : (
              <span className="text-sm text-foreground shrink-0">
                {org.name ?? ""}
              </span>
            )
          }
        />
      </div>

      {hasChanges && isAdmin && (
        <div className="flex items-center gap-2">
          <Button
            size="sm"
            className="rounded-lg"
            onClick={onDomEventFn(async () => {
              if (!saving && modalSignal) {
                await saveProfile(
                  { name, logoFile: pendingLogoFile },
                  modalSignal,
                );
              }
            })}
            disabled={saving}
          >
            {saving
              ? t(($) => {
                  return $.settings.shared.saving;
                })
              : t(($) => {
                  return $.settings.shared.saveChanges;
                })}
          </Button>
          <Button
            variant="ghost"
            size="sm"
            className="rounded-lg text-muted-foreground"
            onClick={() => {
              setName(org.name ?? "");
              clearPendingLogo();
            }}
            disabled={saving}
          >
            {t(($) => {
              return $.settings.shared.discard;
            })}
          </Button>
        </div>
      )}
    </section>
  );
}

function DangerActionRow({
  title,
  description,
  triggerLabel,
  dialogTitle,
  dialogDescription,
  confirmLabel,
  confirmDisabled,
  onConfirm,
  onOpenChange,
  children,
}: {
  readonly title: string;
  readonly description: string;
  readonly triggerLabel: string;
  readonly dialogTitle: string;
  readonly dialogDescription: string;
  readonly confirmLabel: string;
  readonly confirmDisabled: boolean;
  readonly onConfirm: () => Promise<void>;
  readonly onOpenChange?: () => void;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <SettingsCardRow
      title={title}
      description={description}
      control={
        <Dialog onOpenChange={onOpenChange}>
          <DialogTrigger
            render={
              <Button
                variant="destructive"
                size="sm"
                className="shrink-0 gap-1.5"
              >
                {triggerLabel}
              </Button>
            }
          />
          <DialogContent
            closeLabel={t(($) => {
              return $.settings.shared.close;
            })}
          >
            <DialogHeader>
              <DialogTitle>{dialogTitle}</DialogTitle>
              <DialogDescription>{dialogDescription}</DialogDescription>
            </DialogHeader>
            {children}
            <DialogFooter>
              <DialogClose
                render={
                  <Button variant="outline" size="sm">
                    {t(($) => {
                      return $.settings.shared.cancel;
                    })}
                  </Button>
                }
              />
              <Button
                variant="destructive"
                size="sm"
                onClick={onDomEventFn(onConfirm)}
                disabled={confirmDisabled}
              >
                {confirmLabel}
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
      }
    />
  );
}

function DangerZoneSection({ isAdmin }: { isAdmin: boolean }) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.settings.workspace.danger;
    },
    { returnObjects: true },
  );
  const modalSignal = useGet(settingsDialogSignal$);
  const [leaveLoadable, leave] = useLoadableSet(leaveOrg$);
  const [deleteLoadable, deleteWorkspace] = useLoadableSet(deleteOrg$);
  const leaving = leaveLoadable.state === "loading";
  const deleting = deleteLoadable.state === "loading";
  const deleteConfirm = useGet(deleteConfirm$);
  const setDeleteConfirm = useSet(setDeleteConfirm$);
  const resetDeleteConfirm = useSet(resetDeleteConfirm$);

  return (
    <section className="flex flex-col gap-3">
      <h3 className="text-sm font-medium text-foreground">
        {labels.sectionTitle}
      </h3>
      <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
        {isAdmin ? (
          <DangerActionRow
            title={labels.delete.title}
            description={labels.delete.description}
            triggerLabel={t(($) => {
              return $.settings.shared.delete;
            })}
            dialogTitle={labels.delete.titleQuestion}
            dialogDescription={labels.delete.confirmDescription}
            confirmLabel={
              deleting ? labels.delete.progress : labels.delete.button
            }
            confirmDisabled={
              deleting || deleteConfirm !== WORKSPACE_DELETE_CONFIRMATION
            }
            onOpenChange={() => {
              // Opening also resets after an org refresh unmounts the dialog.
              resetDeleteConfirm();
            }}
            onConfirm={async () => {
              if (
                !deleting &&
                deleteConfirm === WORKSPACE_DELETE_CONFIRMATION &&
                modalSignal
              ) {
                await deleteWorkspace(modalSignal);
              }
            }}
          >
            <p className="rounded-lg border border-destructive/30 bg-destructive/5 px-3 py-2 text-[13px] text-foreground">
              {labels.delete.billingDescription}
            </p>
            <Input
              placeholder={WORKSPACE_DELETE_CONFIRMATION}
              value={deleteConfirm}
              onChange={(e) => {
                return setDeleteConfirm(e.target.value);
              }}
            />
          </DangerActionRow>
        ) : (
          <DangerActionRow
            title={labels.leave.title}
            description={labels.leave.description}
            triggerLabel={labels.leave.title}
            dialogTitle={labels.leave.titleQuestion}
            dialogDescription={labels.leave.confirmDescription}
            confirmLabel={leaving ? labels.leave.progress : labels.leave.title}
            confirmDisabled={leaving}
            onConfirm={async () => {
              if (!leaving && modalSignal) {
                await leave(modalSignal);
              }
            }}
          />
        )}
      </div>
    </section>
  );
}

function ComputerLimitRow({
  limit,
  isAdmin,
}: {
  limit: NonNullable<OrgResponse["computerAccessLimit"]>;
  isAdmin: boolean;
}) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.settings.workspace.security;
    },
    { returnObjects: true },
  );
  const modalSignal = useGet(settingsDialogSignal$);
  const [limitSave, saveLimit] = useLoadableSet(setComputerAccessLimit$);
  const failed = limitSave.state === "hasError";
  return (
    <SettingsCardRow
      title={labels.computerLimit}
      description={failed ? labels.limitFailed : labels.computerDescription}
      descriptionRole={failed ? "alert" : undefined}
      control={
        <DropdownMenu>
          <DropdownMenuTrigger
            disabled={!isAdmin || !modalSignal || limitSave.state === "loading"}
            render={
              <Button
                variant="outline"
                size="sm"
                className="shrink-0"
                aria-label={labels.computerLimit}
              />
            }
          >
            {computerDurationLabel(limit)}
            <ChevronDown size={14} aria-hidden />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuRadioGroup
              value={limit}
              aria-label={labels.computerLimit}
              onValueChange={onDomEventFn(async (value: unknown) => {
                if (modalSignal && isAdmin) {
                  await saveLimit(
                    computerAccessDurationSchema.parse(value),
                    modalSignal,
                  );
                }
              })}
            >
              {[...computerAccessDurationSchema.options]
                .reverse()
                .map((value) => {
                  return (
                    <DropdownMenuRadioItem
                      key={value}
                      value={value}
                      closeOnClick
                    >
                      {computerDurationLabel(value)}
                      <DropdownMenuRadioItemIndicator />
                    </DropdownMenuRadioItem>
                  );
                })}
            </DropdownMenuRadioGroup>
          </DropdownMenuContent>
        </DropdownMenu>
      }
    />
  );
}

function SecuritySection({
  org,
  isAdmin,
}: {
  org: OrgResponse;
  isAdmin: boolean;
}) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.settings.workspace.security;
    },
    { returnObjects: true },
  );
  const openPlans = useSet(openSettingsBillingPlans$);
  const modalSignal = useGet(settingsDialogSignal$);
  const [save, update] = useLoadableSet(setOrgReverification$);
  const switches = useLoadable(featureSwitches$);
  const showLimit =
    switches.state === "hasData" &&
    switches.data[FeatureSwitchKey.ComputerAccessLimit];
  const canRequireVerification = org.requireReverification !== undefined;
  const showUpgrade =
    isAdmin &&
    org.tier !== "team" &&
    (!canRequireVerification || (showLimit && !org.computerAccessLimit));
  const locked = (
    <LockKeyhole
      size={16}
      className="shrink-0 text-muted-foreground"
      aria-hidden
    />
  );
  return (
    <section className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h3 className="text-sm font-medium text-foreground">
          {labels.sectionTitle}
        </h3>
        {showUpgrade && (
          <Button
            size="sm"
            onClick={() => {
              openPlans("workspace_security");
            }}
          >
            {labels.upgrade}
          </Button>
        )}
      </div>
      <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
        <SettingsCardRow
          title={labels.title}
          description={
            canRequireVerification
              ? labels.description
              : labels.upgradeDescription
          }
          control={
            canRequireVerification ? (
              <Switch
                aria-label={labels.title}
                checked={org.requireReverification === true}
                disabled={!isAdmin || !modalSignal || save.state === "loading"}
                onCheckedChange={onDomEventFn(async (enabled: boolean) => {
                  if (modalSignal && isAdmin) {
                    await update(enabled, modalSignal);
                  }
                })}
              />
            ) : (
              locked
            )
          }
        />
        {showLimit && (
          <>
            <div className="mx-5 border-t border-divider" />
            {org.computerAccessLimit ? (
              <ComputerLimitRow
                limit={org.computerAccessLimit}
                isAdmin={isAdmin}
              />
            ) : (
              <SettingsCardRow
                title={labels.computerLimit}
                description={labels.computerUpgradeDescription}
                control={locked}
              />
            )}
          </>
        )}
      </div>
    </section>
  );
}

export function OrgGeneralTab() {
  const orgLoadable = useLoadable(org$);
  const org = orgLoadable.state === "hasData" ? orgLoadable.data : undefined;
  const isLoading = orgLoadable.state === "loading";
  const isAdminLoadable = useLoadable(isOrgAdmin$);
  const isAdmin =
    isAdminLoadable.state === "hasData" ? isAdminLoadable.data : false;

  if (isLoading || !org) {
    return <GeneralTabSkeleton />;
  }

  return (
    <div className="flex flex-col gap-8">
      <ProfileSection org={org} isAdmin={isAdmin} />
      <SecuritySection org={org} isAdmin={isAdmin} />
      <DangerZoneSection isAdmin={isAdmin} />
    </div>
  );
}

function GeneralTabSkeleton() {
  const { t } = useTranslation();
  return (
    <div
      className="flex flex-col gap-8"
      role="status"
      aria-label={t(($) => {
        return $.settings.shared.loading;
      })}
    >
      <section className="flex flex-col gap-3">
        <div className="h-4 w-12 rounded bg-muted/50 animate-pulse" />
        <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
          <div className="flex items-center justify-between gap-4 px-5 py-4">
            <div className="min-w-0">
              <div className="h-4 w-8 rounded bg-muted/50 animate-pulse" />
              <div className="h-3 w-48 rounded bg-muted/30 animate-pulse mt-1.5" />
            </div>
            <div className="h-9 w-9 shrink-0 rounded-lg bg-muted/50 animate-pulse" />
          </div>
          <div className="h-0 border-t border-t-gray-400 mx-5" />

          <div className="flex items-center justify-between gap-4 px-5 py-4">
            <div className="min-w-0">
              <div className="h-4 w-10 rounded bg-muted/50 animate-pulse" />
              <div className="h-3 w-40 rounded bg-muted/30 animate-pulse mt-1.5" />
            </div>
            <div className="h-9 w-[220px] shrink-0 rounded-lg bg-muted/30 animate-pulse" />
          </div>
        </div>
      </section>

      <section className="flex flex-col gap-3">
        <div className="h-4 w-20 rounded bg-muted/50 animate-pulse" />
        <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
          <div className="flex items-center justify-between gap-4 px-5 py-4">
            <div className="min-w-0">
              <div className="h-4 w-28 rounded bg-muted/50 animate-pulse" />
              <div className="h-3 w-64 rounded bg-muted/30 animate-pulse mt-1.5" />
            </div>
            <div className="h-8 w-16 shrink-0 rounded-md bg-muted/30 animate-pulse" />
          </div>
        </div>
      </section>
    </div>
  );
}
