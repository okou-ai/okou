// Load this module lazily instead of calling `import("undici")` directly. The
// bundler gives a dynamically imported CommonJS package only a default export,
// so its named exports are undefined in the built CLI.
import { EnvHttpProxyAgent, setGlobalDispatcher } from "undici";

export function installEnvProxyDispatcher(
  options: EnvHttpProxyAgent.Options,
): void {
  setGlobalDispatcher(new EnvHttpProxyAgent(options));
}
