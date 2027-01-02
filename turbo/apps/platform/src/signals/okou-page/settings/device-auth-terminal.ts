import { command, computed, type Computed } from "ccstate";
import {
  renderSignInTerminal,
  type SignInPrompt,
} from "../../../lib/device-auth-terminal.ts";
import { terminalRuntime$ } from "../../terminal-stream.ts";
import { onRef } from "../../utils.ts";
import {
  antigravitySignInSession$,
  showAntigravitySignInAddress$,
} from "./antigravity-device-auth.ts";
import { claudeCodeDeviceAuthFlowStatePersonal$ } from "./claude-code-device-auth.ts";
import { codexDeviceAuthFlowStatePersonal$ } from "./codex-device-auth.ts";

function signInTerminal(prompt$: Computed<SignInPrompt | null>) {
  return onRef(
    command(async ({ get, set }, host: HTMLDivElement, signal: AbortSignal) => {
      const prompt = get(prompt$);
      if (!prompt || !host.clientWidth) {
        return;
      }
      const runtime = await get(terminalRuntime$);
      signal.throwIfAborted();
      await renderSignInTerminal(
        runtime,
        host,
        prompt,
        () => {
          if (prompt.cli === "agy") {
            set(showAntigravitySignInAddress$);
          }
          window.open(prompt.browserUrl, "_blank", "noopener,noreferrer");
        },
        signal,
      );
    }),
  );
}

export const signInTerminals = Object.freeze({
  codex: signInTerminal(
    computed((get) => {
      const flow = get(codexDeviceAuthFlowStatePersonal$);
      return flow.status === "pending"
        ? {
            cli: "codex",
            browserUrl: flow.browserUrl,
            verificationCode: flow.verificationCode,
          }
        : null;
    }),
  ),
  claude: signInTerminal(
    computed((get) => {
      const flow = get(claudeCodeDeviceAuthFlowStatePersonal$);
      return flow.status === "pending"
        ? { cli: "claude", browserUrl: flow.browserUrl }
        : null;
    }),
  ),
  agy: signInTerminal(
    computed((get) => {
      const session = get(antigravitySignInSession$);
      return session ? { cli: "agy", browserUrl: session.browserUrl } : null;
    }),
  ),
});
