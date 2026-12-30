import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ITheme } from "ghostty-web";
import { Check, SwatchBook } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Card, cn } from "@okouai/ui";

import { terminalColorThemes$ } from "../../../../signals/external/feature-switch.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { terminalThemes } from "../../../../signals/terminal-themes.ts";
import {
  colorTheme$,
  type ColorTheme,
  updateColorThemePreference$,
} from "../../../../signals/theme.ts";
import { detach, Reason } from "../../../../signals/utils.ts";

interface ColorThemeOption {
  readonly value: ColorTheme;
  readonly label: string;
}

function useColorThemeOptions(): readonly ColorThemeOption[] {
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

// Keep the same shell output in both windows so only the palette changes.
const sample = Object.freeze({
  directory: "~/okou",
  branch: "main",
  command: "git diff",
  file: "config.toml",
  removed: "-port = 3000",
  added: "+port = 8080",
});

function TerminalPreview({
  palette,
  mode,
}: {
  palette: Required<ITheme>;
  mode: string;
}) {
  const { t } = useTranslation();
  const terminal = t(($) => {
    return $.webTerminal.title;
  });
  return (
    <Card
      role="img"
      aria-label={`${terminal} · ${mode}`}
      className="@container min-w-0 rounded-lg"
      style={{ backgroundColor: palette.background, color: palette.foreground }}
    >
      <div className="relative flex h-8 items-center justify-center border-b border-current/10 bg-current/5 text-xs font-medium">
        <span className="absolute left-3 hidden gap-1 @[156px]:flex">
          {[palette.red, palette.yellow, palette.green].map((color) => {
            return (
              <span
                key={color}
                className="size-2 rounded-full"
                style={{ backgroundColor: color }}
              />
            );
          })}
        </span>
        <span className="hidden whitespace-pre @[240px]:inline">
          {terminal} ·{" "}
        </span>
        {mode}
      </div>
      <div
        dir="ltr"
        className="p-2 font-mono text-xs leading-5 @[240px]:px-4 @[240px]:py-3 @[260px]:text-sm"
      >
        <div>
          <span className="hidden @[240px]:inline">
            <span style={{ color: palette.cyan }}>{sample.directory}</span>{" "}
            <span style={{ color: palette.magenta }}>{sample.branch}</span>{" "}
          </span>
          $ {sample.command}
        </div>
        <div>
          <span style={{ color: palette.blue }}>@@ -1 +1 @@</span>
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
        <div className="flex items-center gap-[1ch]">
          $
          <span
            className="h-[1.1em] w-[1ch]"
            style={{ backgroundColor: palette.cursor }}
          />
        </div>
      </div>
    </Card>
  );
}

export function ColorThemeSettings() {
  const { t } = useTranslation();
  const colorTheme = useGet(colorTheme$);
  const showTerminals = useGet(terminalColorThemes$);
  const pageSignal = useGet(pageSignal$);
  const [updateLoadable, updateColorTheme] = useLoadableSet(
    updateColorThemePreference$,
  );
  const saving = updateLoadable.state === "loading";
  const options = useColorThemeOptions();

  return (
    <div className="flex flex-col gap-4 rounded-xl bg-card p-4 border border-surface-border">
      <div className="flex items-center gap-4">
        <div className="flex h-7 w-7 shrink-0 items-center justify-center">
          <SwatchBook size={22} className="text-muted-foreground" />
        </div>
        <div className="flex min-w-0 flex-1 flex-col gap-1">
          <div className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.settings.preferences.appearance.colorTheme.title;
            })}
          </div>
          <div className="text-sm text-muted-foreground">
            {t(($) => {
              return $.settings.preferences.appearance.colorTheme.description;
            })}
          </div>
        </div>
      </div>
      <div
        className="grid grid-cols-2 gap-2 sm:grid-cols-4"
        role="group"
        aria-label={t(($) => {
          return $.settings.preferences.appearance.colorTheme.title;
        })}
      >
        {options.map(({ value, label }) => {
          const selected = colorTheme === value;
          return (
            <button
              key={value}
              type="button"
              aria-pressed={selected}
              disabled={saving}
              onClick={() => {
                detach(updateColorTheme(value, pageSignal), Reason.DomCallback);
              }}
              className={cn(
                "flex min-w-0 items-center gap-2 rounded-lg border bg-background/80 p-2 text-left transition-[border-color,background-color] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                selected
                  ? "border-[hsl(var(--ring))]"
                  : "border-border hover:border-[hsl(var(--gray-500))] hover:bg-accent",
              )}
            >
              {/* Resolve each palette on its own preview, independently of the selected theme. */}
              <span
                aria-hidden="true"
                data-color-theme={value}
                className="bg-palette-anchor bg-palette-gradient h-8 w-8 shrink-0 rounded-full border border-foreground/5 bg-origin-border"
              />
              <span className="min-w-0 flex-1 truncate text-xs font-medium text-foreground">
                {label}
              </span>
              {selected && (
                <Check
                  size={14}
                  aria-hidden="true"
                  className="shrink-0 text-foreground"
                />
              )}
            </button>
          );
        })}
      </div>
      {showTerminals && (
        <div className="grid grid-cols-2 gap-2">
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
      )}
    </div>
  );
}
