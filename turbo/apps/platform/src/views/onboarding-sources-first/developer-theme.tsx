import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Tooltip, TooltipContent, TooltipTrigger } from "@okouai/ui";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { terminalThemes } from "../../signals/terminal-themes.ts";
import {
  colorTheme$,
  theme$,
  themePreference$,
  updateColorThemePreference$,
  updateThemePreference$,
  type ThemePreference,
} from "../../signals/theme.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { navigateDeveloperGuide$ } from "../../signals/onboarding/developer-guide.ts";
import { useColorThemeOptions } from "../okou-page/components/settings/color-theme-settings.tsx";
import { ThemeMiniature } from "../okou-page/components/settings/theme-mode-settings.tsx";
import { GuideLayout } from "./developer-guide-parts.tsx";
import { TaskScene } from "./developer-guide-visual.tsx";

const THEME_OPTIONS: readonly ThemePreference[] = ["light", "dark", "system"];

const terminalSample = Object.freeze({
  shell: "zsh",
  directory: "~/okou",
  branch: "main",
  command: "git diff",
  file: "config.toml",
  removed: "-port = 3000",
  added: "+port = 8080",
  ready: "✓ 4 tests passed (182ms)",
});

function LiveTerminalPreview() {
  const { t } = useTranslation();
  const colorTheme = useGet(colorTheme$);
  const resolved = useGet(theme$);
  const palette = terminalThemes[colorTheme][resolved];
  const terminal = t(($) => {
    return $.webTerminal.title;
  });
  const mode = t(($) => {
    return resolved === "dark"
      ? $.settings.preferences.appearance.theme.dark
      : $.settings.preferences.appearance.theme.light;
  });
  return (
    <div
      role="img"
      aria-label={`${terminal} · ${mode}`}
      dir="ltr"
      className="overflow-hidden rounded-surface-compact border border-surface-border font-mono text-xs leading-5"
      style={{ backgroundColor: palette.background, color: palette.foreground }}
    >
      <div className="flex items-center gap-1.5 border-b border-current/10 px-3.5 py-2">
        <span
          aria-hidden
          className="size-2.5 rounded-full opacity-70"
          style={{ backgroundColor: palette.red }}
        />
        <span
          aria-hidden
          className="size-2.5 rounded-full opacity-70"
          style={{ backgroundColor: palette.yellow }}
        />
        <span
          aria-hidden
          className="size-2.5 rounded-full opacity-70"
          style={{ backgroundColor: palette.green }}
        />
        <span className="ml-2 truncate text-[11px] opacity-60">
          {terminalSample.directory} — {terminalSample.shell}
        </span>
      </div>
      <div className="grid gap-1 px-4 py-3.5">
        <div className="truncate">
          <span style={{ color: palette.cyan }}>
            {terminalSample.directory}
          </span>{" "}
          <span style={{ color: palette.magenta }}>
            {terminalSample.branch}
          </span>{" "}
          <span>$ {terminalSample.command}</span>{" "}
          <span style={{ color: palette.yellow }}>{terminalSample.file}</span>
        </div>
        <div style={{ color: palette.red }}>{terminalSample.removed}</div>
        <div style={{ color: palette.green }}>{terminalSample.added}</div>
        <div className="pt-1" style={{ color: palette.blue }}>
          {terminalSample.ready}
        </div>
      </div>
    </div>
  );
}

export function DeveloperThemeStep() {
  const { t } = useTranslation();
  const go = useSet(navigateDeveloperGuide$);
  const pageSignal = useGet(pageSignal$);
  const colorTheme = useGet(colorTheme$);
  const currentMode = useGet(themePreference$);
  const [modeLoadable, updateTheme] = useLoadableSet(updateThemePreference$);
  const [colorLoadable, updateColorTheme] = useLoadableSet(
    updateColorThemePreference$,
  );
  const modeSaving = modeLoadable.state === "loading";
  const colorSaving = colorLoadable.state === "loading";
  const colorOptions = useColorThemeOptions();
  const themeLabels = t(
    ($) => {
      return $.settings.preferences.appearance.theme;
    },
    { returnObjects: true },
  );
  const colorThemeTitle = t(($) => {
    return $.settings.preferences.appearance.colorTheme.title;
  });
  const activeColorLabel = colorOptions.find((option) => {
    return option.value === colorTheme;
  })?.label;

  return (
    <GuideLayout
      title={t(($) => {
        return $.onboarding.developer.theme.title;
      })}
      hint={t(($) => {
        return $.onboarding.developer.theme.hint;
      })}
      illustration={<TaskScene />}
      primary={{
        label: t(($) => {
          return $.onboarding.sourcesFirst.common.continue;
        }),
        onClick: () => {
          go({ stage: "goals" });
        },
      }}
    >
      {/* Choices first, then what they look like. */}
      <div className="mx-auto grid w-full max-w-[640px] gap-8">
        <div className="grid gap-2.5">
          <h2 className="text-sm font-medium">{themeLabels.title}</h2>
          <div
            role="group"
            aria-label={themeLabels.title}
            className="grid grid-cols-3 gap-3"
          >
            {THEME_OPTIONS.map((value) => {
              return (
                <button
                  key={value}
                  type="button"
                  aria-pressed={currentMode === value}
                  disabled={modeSaving}
                  onClick={() => {
                    detach(updateTheme(value, pageSignal), Reason.DomCallback);
                  }}
                  className="group/theme flex min-w-0 flex-col items-center gap-1.5 outline-none transition-[scale] duration-150 ease-out motion-safe:active:scale-97"
                >
                  <ThemeMiniature mode={value} />
                  <span className="max-w-full truncate text-xs text-muted-foreground transition-colors duration-150 group-hover/theme:text-foreground group-aria-pressed/theme:text-foreground">
                    {themeLabels[value]}
                  </span>
                </button>
              );
            })}
          </div>
        </div>
        <div className="grid gap-2.5">
          <div className="flex items-baseline gap-2">
            <h2 className="text-sm font-medium">{colorThemeTitle}</h2>
            <span className="text-xs text-muted-foreground">
              {activeColorLabel}
            </span>
          </div>
          <div
            className="flex flex-wrap items-center gap-3"
            role="group"
            aria-label={colorThemeTitle}
          >
            {colorOptions.map(({ value, label }) => {
              return (
                <Tooltip key={value}>
                  <TooltipTrigger
                    render={
                      <button
                        type="button"
                        data-color-theme={value}
                        aria-label={label}
                        aria-pressed={colorTheme === value}
                        disabled={colorSaving}
                        onClick={() => {
                          detach(
                            updateColorTheme(value, pageSignal),
                            Reason.DomCallback,
                          );
                        }}
                        className="relative size-7 shrink-0 rounded-full border border-foreground/10 bg-palette-anchor bg-palette-gradient bg-origin-border outline-2 outline-offset-2 outline-transparent transition-[outline-color,scale] duration-150 ease-out after:absolute after:-inset-1.5 hover:outline-border focus-visible:outline-ring motion-safe:active:scale-95 aria-pressed:outline-foreground"
                      />
                    }
                  />
                  <TooltipContent>{label}</TooltipContent>
                </Tooltip>
              );
            })}
          </div>
        </div>
        <div className="grid gap-2.5">
          <h2 className="text-sm font-medium">
            {t(($) => {
              return $.webTerminal.title;
            })}
          </h2>
          <LiveTerminalPreview />
        </div>
      </div>
    </GuideLayout>
  );
}
