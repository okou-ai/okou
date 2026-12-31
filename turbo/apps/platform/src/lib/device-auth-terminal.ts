import { SANDBOX_CLI_VERSIONS } from "@okouai/core/frameworks";
import type { Ghostty, Terminal } from "ghostty-web";
import { delay } from "signal-timers";

import { IN_VITEST } from "../env.ts";

export const codexSignInWarning =
  "Continue only if you started this login in Codex. If a website or another person gave you this code, cancel.";

export const signInCommands = Object.freeze({
  claude: "claude auth login",
  codex: "codex login --device-auth",
  agy: "agy login --no-browser",
});

export type SignInPrompt =
  | { cli: "codex"; browserUrl: string; verificationCode: string }
  | { cli: "claude" | "agy"; browserUrl: string };

// Match the login prompts of the CLIs pinned in build-template.sh. The Google
// flow must receive the entire redirect to validate its state in the browser.
function sections(prompt: SignInPrompt, ansi: boolean) {
  const color = (code: number, text: string) => {
    return ansi ? `\x1b[${code}m${text}\x1b[0m` : text;
  };
  const url = prompt.browserUrl;
  const label = prompt.cli === "agy" ? url : color(94, url);
  const link = ansi ? `\x1b]8;;${url}\x07${label}\x1b]8;;\x07` : label;
  switch (prompt.cli) {
    case "claude": {
      return [
        { atMs: 0, text: "Opening browser to sign in…\r\n" },
        {
          atMs: 460,
          text: `If the browser didn't open, visit:\r\n${link}\r\n`,
        },
        { atMs: 920, text: "Paste code here if prompted > " },
      ];
    }
    case "agy": {
      return [
        {
          atMs: 0,
          text: "Open this URL in a browser to sign in with Google:\r\n\r\n",
        },
        { atMs: 440, text: `  ${link}\r\n\r\n` },
        { atMs: 900, text: "Paste the full callback URL and press Enter:\r\n" },
      ];
    }
    case "codex": {
      return [
        {
          atMs: 0,
          text: `\r\nWelcome to Codex [v${color(90, SANDBOX_CLI_VERSIONS.codex)}]\r\n${color(90, "OpenAI's command-line coding agent")}\r\n\r\n`,
        },
        {
          atMs: 380,
          text: "Follow these steps to sign in with ChatGPT using device code authorization:\r\n\r\n",
        },
        {
          atMs: 820,
          text: `1. Open this link in your browser and sign in to your account\r\n   ${link}\r\n\r\n`,
        },
        {
          atMs: 1310,
          text: `2. Enter this one-time code ${color(90, "(expires in 15 minutes)")}\r\n   ${color(94, prompt.verificationCode)}\r\n\r\n`,
        },
        {
          atMs: 1650,
          text: color(90, codexSignInWarning) + "\r\n\r\n",
        },
      ];
    }
  }
}

export async function renderSignInTerminal(
  runtime: { Terminal: typeof Terminal; ghostty: Ghostty },
  host: HTMLDivElement,
  prompt: SignInPrompt,
  openApproval: () => void,
  signal: AbortSignal,
) {
  // Only printable session data can enter the VT stream. Pasted credentials
  // stay in the form and never reach Ghostty, a PTY, or the sandbox.
  if (
    new URL(prompt.browserUrl).protocol !== "https:" ||
    !/^[!-~]+$/u.test(prompt.browserUrl) ||
    (prompt.cli === "codex" &&
      !/^[A-Za-z0-9-]+$/u.test(prompt.verificationCode))
  ) {
    return;
  }
  const term = new runtime.Terminal({
    ghostty: runtime.ghostty,
    autoFocus: false,
    disableStdin: true,
    copyOnSelect: false,
    scrollback: 0,
    fontFamily: getComputedStyle(host).fontFamily,
    fontSize: 14,
    theme: {
      background: "#252121",
      foreground: "#eeeef1",
      brightBlue: "#88baff",
      brightBlack: "#a8acbb",
    },
    linkActivation: "click",
    onLinkActivate(href) {
      if (href === prompt.browserUrl && !signal.aborted) {
        openApproval();
      }
    },
  });
  signal.addEventListener(
    "abort",
    () => {
      term.dispose();
    },
    { once: true },
  );
  term.open(host);
  // Ghostty makes the host editable and tabbable even with stdin disabled.
  // Keep Tab and Escape with the dialog and its real form controls.
  host.removeAttribute("contenteditable");
  host.removeAttribute("tabindex");
  if (term.textarea) {
    term.textarea.disabled = true;
  }
  // Ghostty normally consumes touchend to focus its hidden keyboard input.
  // Keep the browser's tap-to-click behavior for links on this read-only display.
  host.addEventListener(
    "touchend",
    (event) => {
      event.stopPropagation();
    },
    { capture: true, signal },
  );
  // Reserve the whole transcript before the first write. Resize redraws the
  // portion already shown, without restarting the prompt or its timers.
  const lines = sections(prompt, false)
    .map(({ text }) => {
      return text;
    })
    .join("")
    .split("\r\n");
  let visible = "\x1b[?25l";
  const fit = () => {
    if (!term.renderer || !host.clientWidth) {
      return;
    }
    term.options.fontSize = host.clientWidth < 580 ? 12 : 14;
    const cell = term.renderer.getMetrics();
    const cols = Math.max(12, Math.floor(host.clientWidth / cell.width));
    const rows = lines.reduce((sum, line) => {
      return sum + Math.max(1, Math.ceil(line.length / cols));
    }, 0);
    term.resize(cols, rows);
    term.write("\x1b[2J\x1b[H" + visible);
  };
  fit();
  window.addEventListener("resize", fit, { signal });
  const reducedMotion = window.matchMedia(
    "(prefers-reduced-motion: reduce)",
  ).matches;
  await Promise.all(
    sections(prompt, true).map(async ({ atMs, text }) => {
      if (atMs && !reducedMotion && !IN_VITEST) {
        await delay(atMs, { signal });
      }
      signal.throwIfAborted();
      visible += text;
      term.write(text);
    }),
  );
}
