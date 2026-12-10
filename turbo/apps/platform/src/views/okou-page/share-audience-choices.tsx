import { ShareRoleSelect } from "./share-role-select.tsx";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";
import type { ReactNode } from "react";
import type { HostedSiteVisibility } from "@okouai/api-contracts/contracts/hosted-site-access";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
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
  saving,
  unavailable,
  onChange,
}: {
  readonly options: readonly AudienceOption[];
  readonly selected: HostedSiteVisibility | undefined;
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
        aria-busy={saving}
        className="-ml-1.5 inline-flex h-6 w-auto max-w-full gap-1 rounded-md border-0 bg-transparent px-1.5 py-0 text-sm font-medium text-foreground shadow-none hover:bg-state-hover"
      >
        <SelectValue className="w-auto" />
      </SelectTrigger>
      <SelectContent align="start" className="w-72">
        {options.map(({ value, Icon, label, description }) => {
          return (
            <SelectItem
              key={value}
              value={value}
              label={label}
              aria-label={label}
              aria-description={description}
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
                    {description}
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
 * pairs an inline DS `Select` (icon + audience + description) with the shared
 * `ShareRoleSelect` when an audience-wide role applies.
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
  const { t } = useTranslation();
  const options = useAudienceOptions(organizationName);
  // Keep the submitted choice selected while it saves rather than clearing
  // the control; a failed save falls back to the saved value.
  const selected = (saving ? pending : null) ?? saved;
  const current = options.find((option) => {
    return option.value === selected;
  });
  const CurrentIcon = current?.Icon ?? LockKeyhole;
  return (
    <>
      <h3 className="mb-2 text-sm font-medium">
        {t(($) => {
          return $.artifacts.people.scope;
        })}
      </h3>
      <div className="flex items-center gap-3">
        <span
          aria-hidden="true"
          className="flex size-9 shrink-0 items-center justify-center rounded-lg border border-border/60 bg-gray-50 text-muted-foreground"
        >
          <CurrentIcon size={16} />
        </span>
        <div className="min-w-0 flex-1">
          <ShareAudienceSelect
            options={options}
            selected={selected}
            saving={saving}
            unavailable={unavailable}
            onChange={(visibility) => {
              onChange(visibility);
            }}
          />
          {current && (
            <p className="flex items-center gap-1.5 text-xs leading-4 text-muted-foreground">
              <span className="min-w-0 truncate">{current.description}</span>
              {saving && (
                <Loader2
                  size={12}
                  aria-hidden="true"
                  className="shrink-0 animate-spin"
                />
              )}
            </p>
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
      {(!role || selected !== "public") && (
        <div className="mt-4">
          {role && (
            <h3 className="mb-2 text-sm font-medium">
              {t(($) => {
                return $.artifacts.people.invitePeople;
              })}
            </h3>
          )}
          {children}
        </div>
      )}
    </>
  );
}
