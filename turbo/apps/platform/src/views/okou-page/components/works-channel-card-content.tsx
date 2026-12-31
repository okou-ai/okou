import { Skeleton } from "@okouai/ui/components/ui/skeleton";
import { Button, type ButtonProps } from "@okouai/ui";
import { Settings } from "lucide-react";
import type { ComponentProps, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { ChannelId } from "../../../signals/okou-page/settings/settings-search.ts";
import { SettingLanding } from "./settings/setting-landing.tsx";

/**
 * Shared layout only; each channel keeps its own surface and connection flow.
 *
 * Every card reads the same way: the logo and name with one action beside them,
 * and one line of text under them. A connected channel says so there; the
 * others say what the channel is for.
 */
export function WorksChannelCardContent({
  channel,
  loading,
  icon,
  title,
  description,
  status,
  showDescription = !status,
  action,
}: {
  /** What search calls the card. */
  readonly channel: ChannelId;
  readonly loading: boolean;
  readonly icon: ReactNode;
  readonly title: string;
  readonly description: ReactNode;
  /** What the channel is connected to, once it is connected. */
  readonly status?: ReactNode;
  readonly showDescription?: boolean;
  readonly action: ReactNode;
}) {
  return (
    <div
      aria-busy={loading}
      tabIndex={-1}
      className="relative flex min-w-0 flex-1 flex-col gap-2 px-5 py-4 outline-none"
    >
      <div className="flex min-h-8 min-w-0 flex-wrap items-center gap-x-3 gap-y-2">
        <div className="flex min-w-0 flex-auto items-center gap-3">
          <span className="flex size-5 shrink-0 items-center justify-center overflow-hidden">
            {icon}
          </span>
          <div className="min-w-0 break-words text-sm font-medium text-foreground">
            {title}
          </div>
        </div>
        {loading ? (
          <Skeleton className="h-8 w-20 rounded-lg" />
        ) : (
          <div className="ml-auto flex min-w-0 max-w-full items-center justify-end gap-2 empty:hidden">
            {action}
          </div>
        )}
      </div>
      {loading ? (
        <div className="flex h-10 flex-col justify-around" aria-hidden="true">
          <Skeleton className="h-3 w-5/6" />
          <Skeleton className="h-3 w-3/5" />
        </div>
      ) : (
        <div className="flex min-w-0 flex-col gap-1 text-[13px] leading-5 text-muted-foreground">
          {status}
          {showDescription ? (
            <div className="min-w-0 break-words">{description}</div>
          ) : null}
        </div>
      )}
      <SettingLanding
        id={`channel:${channel}`}
        className="inset-0 rounded-surface"
      />
    </div>
  );
}

/** The one action of a channel that is not connected yet. */
export function ChannelConnectButton({
  children,
  ...props
}: Omit<ButtonProps, "variant" | "size" | "showTooltip">) {
  const { t } = useTranslation();
  return (
    <Button
      type="button"
      {...props}
      showTooltip={false}
      variant="neutral"
      size="sm"
    >
      {children ??
        t(($) => {
          return $.works.actions.connect;
        })}
    </Button>
  );
}

/**
 * The one action of a connected channel. Its caller renders the menu. The glyph,
 * not its square, lines up with the buttons in the cards beside it.
 */
export function ChannelMenuButton({
  "aria-label": label,
  ...props
}: Omit<
  ComponentProps<typeof Button>,
  "aria-label" | "children" | "variant" | "size" | "showTooltip"
> & { readonly "aria-label": string }) {
  return (
    <Button
      variant="quiet"
      size="icon-sm"
      type="button"
      {...props}
      showTooltip
      aria-label={label}
      className="-mr-2 shrink-0"
    >
      <Settings aria-hidden="true" />
    </Button>
  );
}
