import { cn, surfaceVariants } from "@okouai/ui";
import type { ComponentPropsWithRef, ComponentType, ReactNode } from "react";
import type { SettingId } from "../../../../signals/okou-page/settings/settings-search.ts";
import { SettingLanding } from "./setting-landing.tsx";

/**
 * The hairline between two rows of one group, inset to the text column. It sits
 * two steps lighter than the outline of the surface around it, so it is only
 * just there.
 */
export const SETTINGS_ROW_DIVIDER =
  "border-t border-t-divider first:border-t-0";

/**
 * One group on a Settings page: a heading on the page, and one surface that
 * holds every row under it. All groups share the surface and its 20px inset,
 * so the text column stays put from one page to the next.
 */
export function SettingsGroup({
  title,
  description,
  action,
  footer,
  label,
  setting,
  surfaceClassName,
  className,
  children,
  ...props
}: Omit<ComponentPropsWithRef<"section">, "title"> & {
  readonly title?: ReactNode;
  readonly description?: ReactNode;
  /** One control that acts on the whole group. */
  readonly action?: ReactNode;
  /** A note about the group, under its surface. */
  readonly footer?: ReactNode;
  /** Names a group that shows no heading, or whose heading is not text. */
  readonly label?: string;
  /** What search calls the group, when it lands on all of it. */
  readonly setting?: SettingId;
  readonly surfaceClassName?: string;
}) {
  return (
    <section
      {...props}
      aria-label={label ?? (typeof title === "string" ? title : undefined)}
      className={cn("flex min-w-0 flex-col gap-3", className)}
    >
      {(title !== undefined || action !== undefined) && (
        <SettingsGroupHeading
          title={title}
          description={description}
          action={action}
        />
      )}
      <div
        tabIndex={setting && -1}
        className={surfaceVariants({
          className: cn(
            "@container/settings px-5",
            setting && "relative outline-none",
            surfaceClassName,
          ),
        })}
      >
        {children}
        {setting && (
          <SettingLanding id={setting} className="inset-0 rounded-[inherit]" />
        )}
      </div>
      {footer !== undefined && (
        <div className="text-[13px] text-muted-foreground">{footer}</div>
      )}
    </section>
  );
}

/** The heading of a group whose surface is a table or another component. */
export function SettingsGroupHeading({
  setting,
  title,
  description,
  action,
}: {
  /** What search calls the group under this heading. */
  readonly setting?: SettingId;
  readonly title?: ReactNode;
  readonly description?: ReactNode;
  readonly action?: ReactNode;
}) {
  return (
    <div
      tabIndex={setting && -1}
      className={cn(
        "flex min-h-8 items-end justify-between gap-3",
        setting && "relative outline-none",
      )}
    >
      <div className="flex min-w-0 flex-col gap-0.5">
        <h3 className="text-base font-semibold text-foreground">{title}</h3>
        {description !== undefined && (
          <p className="text-[13px] text-muted-foreground">{description}</p>
        )}
      </div>
      {action !== undefined && (
        <div className="flex shrink-0 items-center gap-2">{action}</div>
      )}
      {setting && (
        <SettingLanding id={setting} className="-inset-x-3 -inset-y-1" />
      )}
    </div>
  );
}

/**
 * One setting: what it is on the left, its control on the right. Only rows that
 * stand for a thing, such as a device or an account, carry an icon.
 *
 * `below` moves a wide control under the text on a narrow frame. `extra` spans
 * the row under both, for a picture or a list that belongs to the setting.
 */
export function SettingsRow({
  setting,
  icon: Icon,
  media,
  title,
  titleId,
  description,
  descriptionId,
  status,
  below = false,
  extra,
  className,
  children,
  ...props
}: Omit<ComponentPropsWithRef<"div">, "title"> & {
  /** What search calls the row. */
  readonly setting?: SettingId;
  readonly icon?: ComponentType<{ size?: number; className?: string }>;
  /** A logo or avatar where the icon would be. */
  readonly media?: ReactNode;
  readonly title: ReactNode;
  readonly titleId?: string;
  readonly description?: ReactNode;
  readonly descriptionId?: string;
  readonly status?: ReactNode;
  readonly below?: boolean;
  readonly extra?: ReactNode;
}) {
  const leading =
    media ??
    (Icon && (
      <span className="flex size-5 shrink-0 items-center justify-center text-muted-foreground">
        <Icon size={18} />
      </span>
    ));
  return (
    <div
      data-slot="settings-row"
      tabIndex={setting && -1}
      {...props}
      className={cn(
        SETTINGS_ROW_DIVIDER,
        "py-3.5",
        setting && "relative outline-none",
        className,
      )}
    >
      {setting && <SettingLanding id={setting} />}
      <div
        className={cn(
          "flex min-h-8 min-w-0 gap-x-6 gap-y-2.5",
          below
            ? "flex-col @md/settings:flex-row @md/settings:items-center"
            : "items-center",
        )}
      >
        <div className="flex min-w-0 flex-1 items-center gap-3">
          {leading}
          <div className="flex min-w-0 flex-1 flex-col gap-0.5">
            <div id={titleId} className="text-sm font-medium text-foreground">
              {title}
            </div>
            {description !== undefined && (
              <div
                id={descriptionId}
                className="max-w-2xl text-pretty text-[13px] text-muted-foreground"
              >
                {description}
              </div>
            )}
            {status}
          </div>
        </div>
        {children !== undefined && (
          <div
            className={cn(
              "flex shrink-0 items-center gap-2",
              below &&
                "max-w-full @max-md/settings:flex-wrap @max-md/settings:shrink",
              below && leading !== undefined && "@max-md/settings:pl-8",
            )}
          >
            {children}
          </div>
        )}
      </div>
      {extra}
    </div>
  );
}
