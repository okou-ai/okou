import { randomUUID } from "node:crypto";
import { Command } from "commander";
import { array, boolean, object, string, uuid } from "zod";
import {
  chromeChannel,
  readChromeProfiles,
} from "@okouai/core/node-tunnel/chrome";
import { openCliTunnel } from "../../lib/remote/tunnel";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { launchBrowserBridge } from "./bridge";
import { runChromeBridge } from "./chrome-bridge";

const tabsSchema = object({
  tabs: array(
    object({
      id: uuid(),
      origin: string(),
      active: boolean(),
      picked: boolean(),
      busy: boolean(),
    }),
  ),
});

export const profilesCommand = new Command("profiles")
  .description(
    "List Chrome profiles for the requested Mac. Requires Computer Control.",
  )
  .requiredOption("--connection-id <id>", "Exact Computer ID")
  .option("--json", "Print profile IDs, display names and status")
  .action(
    withErrorHandler(
      async (options: { connectionId: string; json?: boolean }) => {
        const connectionId = uuid().parse(options.connectionId);
        const tunnel = await openCliTunnel({
          connectionId,
          service: "control",
          services: ["svc:chrome-profiles"],
        });
        try {
          const profiles = await readChromeProfiles(
            tunnel.session,
            AbortSignal.timeout(15000),
          );
          if (options.json)
            console.log(JSON.stringify({ connectionId, profiles }));
          else if (!profiles.length)
            console.log("Open Chrome and connect a profile in Okou Desktop.");
          else
            for (const p of profiles)
              console.log(
                p.profileId,
                JSON.stringify(p.name),
                p.compatible ? "connected" : "update required",
              );
        } finally {
          tunnel.close("Profile discovery finished");
        }
      },
    ),
  );

export const chromeTabsCommand = new Command("tabs")
  .description(
    "List existing tabs in one Chrome profile. Use a picked tab or an explicit, unambiguous target.",
  )
  .requiredOption("--connection-id <id>", "Exact Computer ID")
  .requiredOption("--profile-id <id>", "Profile ID from browser profiles")
  .option("--json", "Print tab handles and safe origins")
  .action(
    withErrorHandler(
      async (options: {
        connectionId: string;
        profileId: string;
        json?: boolean;
      }) => {
        const connectionId = uuid().parse(options.connectionId);
        const profileId = uuid().parse(options.profileId);
        const tunnel = await openCliTunnel({
          connectionId,
          service: "control",
          services: ["svc:chrome"],
        });
        try {
          const stream = await tunnel.session.openStream("svc:chrome", {
            ...tunnel.thread,
            reason: "List tabs in the selected Chrome profile",
          });
          const output = tabsSchema.safeParse(
            await chromeChannel(stream).exchange({ kind: "tabs", profileId }),
          );
          if (!output.success)
            throw new Error(
              "Profile unavailable. Check Chrome and list profiles again.",
            );
          if (options.json)
            console.log(
              JSON.stringify({ connectionId, profileId, ...output.data }),
            );
          else
            for (const t of output.data.tabs)
              console.log(
                t.id,
                t.origin,
                t.picked ? "picked" : "",
                t.busy ? "busy" : "",
              );
        } finally {
          tunnel.close("Tab discovery finished");
        }
      },
    ),
  );

export const internalChromeCommand = new Command("__chrome")
  .argument("<device>")
  .argument("<profile>")
  .argument("<tab>")
  .argument("<key>")
  .option("--title <title>")
  .action(withErrorHandler(runChromeBridge));

export type ChromeOptions = {
  connectionId?: string;
  profileId?: string;
  tab?: string;
  newTab?: boolean;
  title?: string;
  json?: boolean;
};

export async function attachChrome(
  options: ChromeOptions,
  connect: (url: string, session: string) => void,
) {
  if (options.title !== undefined && options.tab !== undefined) {
    throw new Error(
      "Use --title only with a new Chrome tab, never with --tab.",
    );
  }
  if (
    !options.connectionId ||
    !options.profileId ||
    (options.tab && options.newTab)
  ) {
    throw new Error(
      "Specify --connection-id and --profile-id with either --tab or --new-tab. Use browser profiles first.",
    );
  }
  const connectionId = uuid().parse(options.connectionId);
  const profileId = uuid().parse(options.profileId);
  const tab = options.tab ? uuid().parse(options.tab) : "new";
  const key = randomUUID();
  const session = "okou-chrome-" + randomUUID();
  const bridge = await launchBrowserBridge({
    connectionId,
    profileId,
    tab,
    key,
    title: options.title?.trim(),
  });
  try {
    connect(bridge.endpoint, session);
    bridge.detach();
  } catch (error) {
    await bridge.stop();
    throw error;
  }
  const guidance =
    "Use agent-browser --session " +
    session +
    " snapshot -i. Use current refs only. Use this session for page reads, fill, check, select, press and screenshot. " +
    "Before submitting a form, verify the data and destination against the user's request. A manual edit alone does not authorize submission. Ask if authorization is unclear. " +
    "Verify page effects. Stop on unsupported actions or user takeover. Never replay uncertain input. End with agent-browser --session " +
    session +
    " close to detach without closing the tab.";
  if (options.json)
    console.log(
      JSON.stringify({
        connectionId,
        profileId,
        tab,
        agentBrowserSession: session,
        guidance,
      }),
    );
  else console.log(guidance);
}
