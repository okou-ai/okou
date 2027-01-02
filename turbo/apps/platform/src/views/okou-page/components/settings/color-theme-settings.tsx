import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ITheme } from "ghostty-web";
import { useTranslation } from "react-i18next";
import { Tooltip, TooltipContent, TooltipTrigger } from "@okouai/ui";

import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { terminalThemes } from "../../../../signals/terminal-themes.ts";
import {
  colorTheme$,
  type ColorTheme,
  updateColorThemePreference$,
} from "../../../../signals/theme.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { SettingsRow } from "./settings-list.tsx";

export interface ColorThemeOption {
  readonly value: ColorTheme;
  readonly label: string;
}

export function useColorThemeOptions(): readonly ColorThemeOption[] {
  const { t } = useTranslation();

  return [
    {
      value: "default",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.default;
      }),
    },
    {
      value: "golden-hour",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.goldenHour;
      }),
    },
    {
      value: "citrus-spark",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.citrusSpark;
      }),
    },
    {
      value: "berry-blush",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.berryBlush;
      }),
    },
    {
      value: "cotton-sky",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.cottonSky;
      }),
    },
    {
      value: "blue-horizon",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.blueHorizon;
      }),
    },
    {
      value: "daydream",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.daydream;
      }),
    },
    {
      value: "deep-lagoon",
      label: t(($) => {
        return $.settings.preferences.appearance.colorTheme.options.deepLagoon;
      }),
    },
  ];
}

// The same shell output in both halves, so only the palette changes.
const sample = Object.freeze({
  directory: "~/okou",
  branch: "main",
  command: "git diff",
  file: "config.toml",
  removed: "-port = 3000",
  added: "+port = 8080",
});

/** One half of the sample: the web terminal as it looks in light or in dark. */
function TerminalPreview({
  palette,
  mode,
}: {
  readonly palette: Required<ITheme>;
  readonly mode: string;
}) {
  const { t } = useTranslation();
  const terminal = t(($) => {
    return $.webTerminal.title;
  });
  return (
    <div
      role="img"
      aria-label={`${terminal} · ${mode}`}
      dir="ltr"
      className="@container min-w-0 px-4 py-2.5 font-mono text-xs leading-4.5"
      style={{ backgroundColor: palette.background, color: palette.foreground }}
    >
      <div className="truncate">
        <span className="hidden @[240px]:inline">
          <span style={{ color: palette.cyan }}>{sample.directory}</span>{" "}
          <span style={{ color: palette.magenta }}>{sample.branch}</span>{" "}
        </span>
        $ {sample.command}
        <span
          className="hidden @[240px]:inline"
          style={{ color: palette.yellow }}
        >
          {" "}
          {sample.file}
        </span>
      </div>
      <div style={{ color: palette.red }}>{sample.removed}</div>
      <div style={{ color: palette.green }}>{sample.added}</div>
    </div>
  );
}

export function ColorThemeSettings() {
  const { t } = useTranslation();
  const colorTheme = useGet(colorTheme$);
  const pageSignal = useGet(pageSignal$);
  const [updateLoadable, updateColorTheme] = useLoadableSet(
    updateColorThemePreference$,
  );
  const saving = updateLoadable.state === "loading";
  const options = useColorThemeOptions();
  const title = t(($) => {
    return $.settings.preferences.appearance.colorTheme.title;
  });

  return (
    <SettingsRow
      setting="color-theme"
      below
      title={title}
      description={t(($) => {
        return $.settings.preferences.appearance.colorTheme.description;
      })}
      extra={
        <div className="mt-3 grid grid-cols-2 overflow-hidden rounded-surface-compact border border-surface-border">
          <TerminalPreview
            palette={terminalThemes[colorTheme].light}
            mode={t(($) => {
              return $.settings.preferences.appearance.theme.light;
            })}
          />
          <TerminalPreview
            palette={terminalThemes[colorTheme].dark}
            mode={t(($) => {
              return $.settings.preferences.appearance.theme.dark;
            })}
          />
        </div>
      }
    >
      <span className="text-[13px] text-muted-foreground @md/list-group:mr-1">
        {
          options.find((option) => {
            return option.value === colorTheme;
          })?.label
        }
      </span>
      <div
        className="flex flex-wrap items-center gap-2 @md/list-group:gap-3"
        role="group"
        aria-label={title}
      >
        {options.map(({ value, label }) => {
          return (
            <Tooltip key={value}>
              <TooltipTrigger
                render={
                  // Each swatch resolves its own palette, whatever theme the
                  // app is using.
                  <button
                    type="button"
                    data-color-theme={value}
                    aria-label={label}
                    aria-pressed={colorTheme === value}
                    disabled={saving}
                    onClick={() => {
                      detach(
                        updateColorTheme(value, pageSignal),
                        Reason.DomCallback,
                      );
                    }}
                    className="relative size-6 shrink-0 rounded-full border border-foreground/10 bg-palette-anchor bg-palette-gradient bg-origin-border outline-2 outline-offset-2 outline-transparent transition-[outline-color,scale] duration-150 ease-out after:absolute after:-inset-1.5 hover:outline-border focus-visible:outline-ring motion-safe:active:scale-95 aria-pressed:outline-foreground"
                  />
                }
              />
              <TooltipContent>{label}</TooltipContent>
            </Tooltip>
          );
        })}
      </div>
    </SettingsRow>
  );
}
