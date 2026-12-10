import { ShareRoleSelect } from "./share-role-select.tsx";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";
import type { ReactNode } from "react";
import type { HostedSiteVisibility } from "@okouai/api-contracts/contracts/hosted-site-access";
import {
  MENU_ROW_HEIGHT_CLASS,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  cn,
} from "@okouai/ui";
import { Building2, Globe, Loader2, LockKeyhole } from "lucide-react";
import { useTranslation } from "react-i18next";

function useAudienceOptions(organizationName: string | null) {
  const { t } = useTranslation();
  return [
    {
      value: "private",
      Icon: LockKeyhole,
      label: t(($) => {
        return $.artifacts.people.restricted;
      }),
      description: t(($) => {
        return $.artifacts.people.restrictedDescription;
      }),
    },
    {
      value: "organization",
      Icon: Building2,
      label: t(($) => {
        return $.artifacts.people.workspace;
      }),
      description:
        organizationName === null
          ? t(($) => {
              return $.artifacts.people.workspaceDescriptionUnnamed;
            })
          : t(
              ($) => {
                return $.artifacts.people.workspaceDescription;
              },
              { organization: organizationName },
            ),
    },
    {
      value: "public",
      Icon: Globe,
      label: t(($) => {
        return $.artifacts.people.anyone;
      }),
      description: t(($) => {
        return $.artifacts.sharing.publicOption;
      }),
    },
  ] as const;
}

type AudienceOption = ReturnType<typeof useAudienceOptions>[number];

function ShareAudienceSelect({
  options,
  selected,
  description,
  saving,
  unavailable,
  onChange,
}: {
  readonly options: readonly AudienceOption[];
  readonly selected: HostedSiteVisibility | undefined;
  readonly description: string | undefined;
  readonly saving: boolean;
  readonly unavailable: boolean;
  readonly onChange: (visibility: HostedSiteVisibility) => void;
}) {
  const { t } = useTranslation();
  const items = options.map(({ value, label }) => {
    return { value, label };
  });
  return (
    /* `null` keeps the control controlled while the audience is unknown. */
    <Select<HostedSiteVisibility>
      items={items}
      disabled={unavailable}
      value={selected ?? null}
      onValueChange={(visibility) => {
        if (visibility) {
          onChange(visibility);
        }
      }}
    >
      <SelectTrigger
        aria-label={t(($) => {
          return $.artifacts.sharing.accessLabel;
        })}
        aria-description={description}
        aria-busy={saving}
        className="-ml-1.5 inline-flex h-7 w-auto max-w-full gap-1 rounded-md border-0 bg-transparent px-1.5 py-0 text-sm font-normal text-foreground shadow-none hover:bg-state-hover"
      >
        <SelectValue className="w-auto" />
      </SelectTrigger>
      <SelectContent align="start" className="w-72">
        {options.map(({ value, Icon, label, description: itemDescription }) => {
          return (
            <SelectItem
              key={value}
              value={value}
              label={label}
              aria-label={label}
              aria-description={itemDescription}
              className="items-start"
            >
              <span className="flex items-start gap-2.5">
                <Icon
                  size={16}
                  aria-hidden="true"
                  className="mt-0.5 shrink-0 text-muted-foreground"
                />
                <span className="min-w-0 flex-1">
                  <span className="block text-sm leading-5">{label}</span>
                  <span className="block text-xs leading-4 text-muted-foreground">
                    {itemDescription}
                  </span>
                </span>
              </span>
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}

/**
 * Audience selection is a data-input setting rather than view navigation, so it
 * uses a standard DS `Select` aligned on the same 16px-icon row rail as the
 * settings below it (`Show Okou banner`, `Customize URL`).
 */
export function ShareAudienceChoices({
  selected: saved,
  role,
  pending,
  organizationName,
  saving,
  unavailable,
  onChange,
  children,
}: {
  readonly selected: HostedSiteVisibility | undefined;
  readonly role?: ArtifactShareRole;
  /** The last submitted choice; shown only while it is being saved. */
  readonly pending: HostedSiteVisibility | null;
  readonly organizationName: string | null;
  readonly saving: boolean;
  readonly unavailable: boolean;
  readonly onChange: (
    visibility: HostedSiteVisibility,
    role?: ArtifactShareRole,
  ) => void;
  readonly children: ReactNode;
}) {
  const options = useAudienceOptions(organizationName);
  // Keep the submitted choice selected while it saves rather than clearing
  // the control; a failed save falls back to the saved value.
  const selected = (saving ? pending : null) ?? saved;
  const current = options.find((option) => {
    return option.value === selected;
  });
  const CurrentIcon = current?.Icon ?? LockKeyhole;
  const showPeople = !role || selected !== "public";
  return (
    <>
      {showPeople && (
        <>
          {children}
          <div className="-mx-4 my-3 border-t border-border" />
        </>
      )}
      <div
        className={cn(
          "flex items-center justify-between gap-2",
          MENU_ROW_HEIGHT_CLASS,
        )}
      >
        <CurrentIcon
          size={16}
          aria-hidden="true"
          className="shrink-0 text-muted-foreground"
        />
        <div className="flex min-w-0 flex-1 items-center gap-1.5">
          <ShareAudienceSelect
            options={options}
            selected={selected}
            description={current?.description}
            saving={saving}
            unavailable={unavailable}
            onChange={(visibility) => {
              onChange(visibility);
            }}
          />
          {saving && (
            <Loader2
              size={12}
              aria-hidden="true"
              className="shrink-0 animate-spin text-muted-foreground"
            />
          )}
        </div>
        {role && selected && selected !== "private" && (
          <ShareRoleSelect
            value={role}
            label={current?.label ?? ""}
            disabled={unavailable || saving}
            className="-mr-1.5"
            onChange={(next) => {
              return onChange(selected, next);
            }}
          />
        )}
      </div>
    </>
  );
}
