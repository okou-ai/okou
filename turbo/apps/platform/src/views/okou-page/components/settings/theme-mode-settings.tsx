import { cn } from "@okouai/ui";
import type { ITheme } from "ghostty-web";
import { useGet, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";

import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { terminalThemes } from "../../../../signals/terminal-themes.ts";
import {
  colorTheme$,
  themePreference$,
  updateThemePreference$,
  type ThemePreference,
} from "../../../../signals/theme.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { SettingsRow } from "./settings-list.tsx";

const THEME_OPTIONS: readonly ThemePreference[] = ["light", "dark", "system"];

/** The app in miniature: a sidebar, a short exchange and the composer. */
function AppMiniature({
  palette,
  className,
}: {
  readonly palette: Required<ITheme>;
  readonly className?: string;
}) {
  return (
    <span
      className={cn("absolute inset-0 flex", className)}
      style={{ backgroundColor: palette.background, color: palette.foreground }}
    >
      <span className="flex w-1/4 flex-col gap-1 bg-current/5 p-1.5">
        <span className="size-1.5 rounded-full bg-palette-anchor bg-palette-gradient" />
        <span className="mt-0.5 h-0.5 w-full rounded-full bg-current/25" />
        <span className="h-0.5 w-2/3 rounded-full bg-current/15" />
      </span>
      <span className="flex flex-1 flex-col gap-1 p-1.5">
        <span className="h-1.5 w-2/5 self-end rounded-full bg-current/15" />
        <span className="mt-0.5 h-0.5 w-3/4 rounded-full bg-current/25" />
        <span className="h-0.5 w-1/2 rounded-full bg-current/25" />
        <span className="mt-auto flex h-3 items-center justify-end rounded-sm border border-current/20 px-0.5">
          <span className="size-1.5 rounded-full bg-palette-anchor bg-palette-gradient" />
        </span>
      </span>
    </span>
  );
}

export function ThemeMiniature({ mode }: { readonly mode: ThemePreference }) {
  const colorTheme = useGet(colorTheme$);
  const { light, dark } = terminalThemes[colorTheme];
  return (
    <span
      aria-hidden="true"
      data-color-theme={colorTheme}
      className="relative block aspect-[8/5] w-full overflow-hidden rounded-lg border border-surface-border outline-2 outline-offset-2 outline-transparent transition-[outline-color] duration-150 ease-out group-hover/theme:outline-border group-focus-visible/theme:outline-ring group-aria-pressed/theme:outline-foreground"
    >
      <AppMiniature palette={mode === "dark" ? dark : light} />
      {mode === "system" && (
        <AppMiniature palette={dark} className="[clip-path:inset(0_0_0_50%)]" />
      )}
    </span>
  );
}

export function ThemeModeSettings() {
  const { t } = useTranslation();
  const preference = useLoadable(themePreference$);
  const current = preference.state === "hasData" ? preference.data : "system";
  const [update, updateTheme] = useLoadableSet(updateThemePreference$);
  const pageSignal = useGet(pageSignal$);
  const labels = t(
    ($) => {
      return $.settings.preferences.appearance.theme;
    },
    { returnObjects: true },
  );

  return (
    <SettingsRow
      setting="theme"
      below
      title={labels.title}
      description={labels.description}
    >
      <div
        role="group"
        aria-label={labels.title}
        className="grid w-full max-w-xs grid-cols-3 gap-3 pt-0.5 @md/list-group:w-76"
      >
        {THEME_OPTIONS.map((value) => {
          return (
            <button
              key={value}
              type="button"
              aria-pressed={current === value}
              disabled={update.state === "loading"}
              onClick={() => {
                detach(updateTheme(value, pageSignal), Reason.DomCallback);
              }}
              className="group/theme flex min-w-0 flex-col items-center gap-1.5 outline-none transition-[scale] duration-150 ease-out motion-safe:active:scale-97"
            >
              <ThemeMiniature mode={value} />
              <span className="max-w-full truncate text-xs text-muted-foreground transition-colors duration-150 group-hover/theme:text-foreground group-aria-pressed/theme:text-foreground">
                {labels[value]}
              </span>
            </button>
          );
        })}
      </div>
    </SettingsRow>
  );
}
