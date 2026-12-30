import { computed } from "ccstate";
import { terminalColorThemes$ } from "./external/feature-switch.ts";
import { type ColorTheme, colorTheme$, theme$ } from "./theme.ts";
import type { ITheme } from "ghostty-web";

type AnsiColor =
  "black" | "red" | "green" | "yellow" | "blue" | "magenta" | "cyan" | "white";

type Palette = {
  background: string;
  foreground: string;
  cursor: string;
  selectionBackground: string;
} & Record<AnsiColor, [normal: string, bright: string]>;

function palette({
  background,
  foreground,
  cursor,
  selectionBackground,
  black: [black, brightBlack],
  red: [red, brightRed],
  green: [green, brightGreen],
  yellow: [yellow, brightYellow],
  blue: [blue, brightBlue],
  magenta: [magenta, brightMagenta],
  cyan: [cyan, brightCyan],
  white: [white, brightWhite],
}: Palette): Required<ITheme> {
  return {
    background,
    foreground,
    cursor,
    cursorAccent: background,
    selectionBackground,
    selectionForeground: foreground,
    black,
    red,
    green,
    yellow,
    blue,
    magenta,
    cyan,
    white,
    brightBlack,
    brightRed,
    brightGreen,
    brightYellow,
    brightBlue,
    brightMagenta,
    brightCyan,
    brightWhite,
  };
}

// Adapted from the Ghostty variants in iTerm2-Color-Schemes. Tint the
// surfaces for Okou and keep the six chromatic ANSI pairs at >= 4.5:1
// against their canvas. Explicit RGB from the remote program stays intact.
export const terminalThemes = {
  // Ayu
  default: {
    light: palette({
      background: "#fcfaf7",
      foreground: "#514d47",
      cursor: "#ac6000",
      selectionBackground: "#ffe1ae",
      black: ["#000000", "#686868"],
      red: ["#b43a40", "#c2474b"],
      green: ["#327500", "#5b7c00"],
      yellow: ["#8d5d00", "#9a6600"],
      blue: ["#006ba7", "#0075b7"],
      magenta: ["#7c53a2", "#885faf"],
      cyan: ["#007457", "#008161"],
      white: ["#bababa", "#d1d1d1"],
    }),
    dark: palette({
      background: "#201f1d",
      foreground: "#e0dcd5",
      cursor: "#ffa500",
      selectionBackground: "#58401d",
      black: ["#11151c", "#888888"],
      red: ["#ea6c73", "#ff7e85"],
      green: ["#7fd962", "#aad94c"],
      yellow: ["#f9af4f", "#ffb454"],
      blue: ["#53bdfa", "#59c2ff"],
      magenta: ["#cda1fa", "#d2a6ff"],
      cyan: ["#90e1c6", "#95e6cb"],
      white: ["#c7c7c7", "#ffffff"],
    }),
  },
  // Gruvbox
  "golden-hour": {
    light: palette({
      background: "#fbf1d7",
      foreground: "#3c3836",
      cursor: "#9f5d00",
      selectionBackground: "#efd697",
      black: ["#fbf1c7", "#796a5c"],
      red: ["#c11310", "#9d0006"],
      green: ["#656400", "#726d00"],
      yellow: ["#835900", "#965f00"],
      blue: ["#296a6e", "#076678"],
      magenta: ["#94486c", "#8f3f71"],
      cyan: ["#396c3c", "#3e7755"],
      white: ["#7c6f64", "#3c3836"],
    }),
    dark: palette({
      background: "#292521",
      foreground: "#ebdbb2",
      cursor: "#fabd2f",
      selectionBackground: "#594423",
      black: ["#282828", "#9b8c7d"],
      red: ["#fa5547", "#ff8c7a"],
      green: ["#98971a", "#b8bb26"],
      yellow: ["#d79921", "#fabd2f"],
      blue: ["#59999c", "#92b4a7"],
      magenta: ["#c7769a", "#e395aa"],
      cyan: ["#689d6a", "#8ec07c"],
      white: ["#a89984", "#ebdbb2"],
    }),
  },
  // Ayu with lime accents
  "citrus-spark": {
    light: palette({
      background: "#fcfcef",
      foreground: "#474d2a",
      cursor: "#6b7a00",
      selectionBackground: "#e6efae",
      black: ["#000000", "#686868"],
      red: ["#b63c42", "#c2474b"],
      green: ["#586e00", "#458010"],
      yellow: ["#816100", "#826e00"],
      blue: ["#006ba7", "#0077b9"],
      magenta: ["#7d55a4", "#885faf"],
      cyan: ["#007457", "#008161"],
      white: ["#bababa", "#d1d1d1"],
    }),
    dark: palette({
      background: "#262a1d",
      foreground: "#e7ebce",
      cursor: "#d4ed58",
      selectionBackground: "#444f1f",
      black: ["#171b24", "#919191"],
      red: ["#ed8274", "#fc9082"],
      green: ["#b5d329", "#d5ff80"],
      yellow: ["#f4e33c", "#fff482"],
      blue: ["#6dcbfa", "#73d0ff"],
      magenta: ["#dabafa", "#dfbfff"],
      cyan: ["#90e1c6", "#95e6cb"],
      white: ["#c7c7c7", "#ffffff"],
    }),
  },
  // Rosé Pine
  "berry-blush": {
    light: palette({
      background: "#fff6f8",
      foreground: "#502d40",
      cursor: "#c22e5a",
      selectionBackground: "#f9d7e4",
      black: ["#f2e9e1", "#746f81"],
      red: ["#9b4c64", "#a6576e"],
      green: ["#267256", "#146449"],
      yellow: ["#8e5800", "#9e6300"],
      blue: ["#2f6e79", "#3b7984"],
      magenta: ["#9c4680", "#a3396a"],
      cyan: ["#9d4e4c", "#a95956"],
      white: ["#575279", "#575279"],
    }),
    dark: palette({
      background: "#2a1d25",
      foreground: "#f2dfe7",
      cursor: "#ed7498",
      selectionBackground: "#613049",
      black: ["#26233a", "#8a86a3"],
      red: ["#eb6f92", "#fc7ea1"],
      green: ["#98d5ac", "#afe7bf"],
      yellow: ["#f6c177", "#f6c177"],
      blue: ["#9ccfd8", "#9ccfd8"],
      magenta: ["#e4abc8", "#f9b4dc"],
      cyan: ["#ebbcba", "#ebbcba"],
      white: ["#e0def4", "#e0def4"],
    }),
  },
  // Catppuccin
  "cotton-sky": {
    light: palette({
      background: "#f6f5fb",
      foreground: "#4c4f69",
      cursor: "#aa527f",
      selectionBackground: "#efd9ea",
      black: ["#bcc0cc", "#6b6f7c"],
      red: ["#c80033", "#dc0039"],
      green: ["#1c7300", "#207f00"],
      yellow: ["#8f5700", "#9a6100"],
      blue: ["#0c56e4", "#2867e3"],
      magenta: ["#a5358b", "#a3508f"],
      cyan: ["#006f75", "#007a80"],
      white: ["#5c5f77", "#6c6f85"],
    }),
    dark: palette({
      background: "#252331",
      foreground: "#e1dcf3",
      cursor: "#e4abc8",
      selectionBackground: "#523752",
      black: ["#45475a", "#888ca3"],
      red: ["#f38ba8", "#f7aec2"],
      green: ["#a6e3a1", "#c2ecbf"],
      yellow: ["#f9e2af", "#fcd682"],
      blue: ["#89b4fa", "#aeccfc"],
      magenta: ["#f5c2e7", "#f398da"],
      cyan: ["#94e2d5", "#b1eae1"],
      white: ["#bac2de", "#a6adc8"],
    }),
  },
  // OneNord
  "blue-horizon": {
    light: palette({
      background: "#f6f8fc",
      foreground: "#2e3440",
      cursor: "#3758a1",
      selectionBackground: "#d3e3f7",
      black: ["#2e3440", "#646a76"],
      red: ["#b43a40", "#b84d51"],
      green: ["#117600", "#3a7a79"],
      yellow: ["#b43c00", "#9f6022"],
      blue: ["#2365af", "#1b40a6"],
      magenta: ["#923cbc", "#8d5ca5"],
      cyan: ["#006f79", "#4b7675"],
      white: ["#b2b6bd", "#eceff4"],
    }),
    dark: palette({
      background: "#272e3a",
      foreground: "#e5e9f0",
      cursor: "#92b3fc",
      selectionBackground: "#3b4d70",
      black: ["#3b4252", "#8b96ac"],
      red: ["#e8737c", "#ff9a9f"],
      green: ["#9ec183", "#9ec183"],
      yellow: ["#ebcb8b", "#ebcb8b"],
      blue: ["#81a1c1", "#97b8d8"],
      magenta: ["#b988b0", "#d8a6cf"],
      cyan: ["#88c0d0", "#91bebd"],
      white: ["#e5e9f0", "#eceff4"],
    }),
  },
  // Tokyo Night
  daydream: {
    light: palette({
      background: "#f4f4ff",
      foreground: "#414578",
      cursor: "#7351b7",
      selectionBackground: "#dedbfa",
      black: ["#e9e9ed", "#6a6e8b"],
      red: ["#c5004a", "#d71355"],
      green: ["#4e6a2f", "#507812"],
      yellow: ["#7c5c2e", "#916613"],
      blue: ["#045fc8", "#0969dc"],
      magenta: ["#8139d6", "#8b47e2"],
      cyan: ["#006b90", "#00769e"],
      white: ["#6172b0", "#3760bf"],
    }),
    dark: palette({
      background: "#222338",
      foreground: "#d0d8ff",
      cursor: "#b799f8",
      selectionBackground: "#473c6c",
      black: ["#15161e", "#838baf"],
      red: ["#f7768e", "#ff899d"],
      green: ["#9ece6a", "#9fe044"],
      yellow: ["#e0af68", "#faba4a"],
      blue: ["#7aa2f7", "#8db0ff"],
      magenta: ["#bb9af7", "#c7a9ff"],
      cyan: ["#7dcfff", "#a4daff"],
      white: ["#a9b1d6", "#c0caf5"],
    }),
  },
  // Flexoki
  "deep-lagoon": {
    light: palette({
      background: "#f4fbf9",
      foreground: "#183b37",
      cursor: "#017562",
      selectionBackground: "#bde7dc",
      black: ["#100f0f", "#747269"],
      red: ["#af3029", "#c64338"],
      green: ["#566d00", "#667708"],
      yellow: ["#826100", "#8d6c00"],
      blue: ["#205ea6", "#3275ad"],
      magenta: ["#a02f6f", "#b54781"],
      cyan: ["#05736b", "#007f77"],
      white: ["#6f6e69", "#cecdc3"],
    }),
    dark: palette({
      background: "#1c2b2a",
      foreground: "#d1e7e1",
      cursor: "#53c6b3",
      selectionBackground: "#204f49",
      black: ["#100f0f", "#92918e"],
      red: ["#ed6658", "#ff8f82"],
      green: ["#879a39", "#9dba54"],
      yellow: ["#d0a215", "#d4a840"],
      blue: ["#5496d0", "#91b5f4"],
      magenta: ["#df6ca6", "#ff86c3"],
      cyan: ["#3aa99f", "#53c6b3"],
      white: ["#878580", "#cecdc3"],
    }),
  },
} satisfies Record<ColorTheme, Record<"light" | "dark", Required<ITheme>>>;

// Ghostty's iTerm2 Solarized palettes share the accent colors.
const solarized = {
  black: "#073642",
  red: "#dc322f",
  green: "#859900",
  yellow: "#b58900",
  blue: "#268bd2",
  magenta: "#d33682",
  cyan: "#2aa198",
  brightRed: "#cb4b16",
  brightGreen: "#586e75",
  brightYellow: "#657b83",
  brightBlue: "#839496",
  brightMagenta: "#6c71c4",
  brightCyan: "#93a1a1",
  brightWhite: "#fdf6e3",
} satisfies ITheme;

const solarizedLight = {
  ...solarized,
  white: "#bbb5a2",
  brightBlack: "#002b36",
  foreground: "#657b83",
  background: "#fdf6e3",
  cursor: "#657b83",
  cursorAccent: "#eee8d5",
  selectionForeground: "#586e75",
  selectionBackground: "#eee8d5",
} satisfies ITheme;

const solarizedDark = {
  ...solarized,
  white: "#eee8d5",
  brightBlack: "#335e69",
  foreground: "#839496",
  background: "#002b36",
  cursor: "#839496",
  cursorAccent: "#073642",
  selectionForeground: "#93a1a1",
  selectionBackground: "#073642",
} satisfies ITheme;

export const terminalTheme$ = computed((get) => {
  const mode = get(theme$);
  if (!get(terminalColorThemes$)) {
    return mode === "dark" ? solarizedDark : solarizedLight;
  }
  return terminalThemes[get(colorTheme$)][mode];
});
