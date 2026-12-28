// OKS2 command 8 uses a single byte, unlike the u32 display commands.
export const privacyStyles = ["off", "work", "cloud", "peek", "black"] as const;
export type PrivacyStyle = (typeof privacyStyles)[number];

const events = ["applied", "unavailable", "locked", "lockFailed"] as const;
export interface DesktopPrivacy {
  readonly current: PrivacyStyle;
  readonly last: PrivacyStyle;
  readonly pending?: PrivacyStyle;
  readonly event?: (typeof events)[number];
}

export function privacyScreen(
  send: (data: Uint8Array<ArrayBuffer>) => void,
  remember: (style: PrivacyStyle) => void,
  current: PrivacyStyle = "off",
) {
  let status: DesktopPrivacy = {
    current,
    last: current === "off" ? "work" : current,
  };
  return {
    get status() {
      return status;
    },
    request(style: PrivacyStyle) {
      if (status.pending || status.current === style) {
        return;
      }
      status = { ...status, pending: style, event: undefined };
      send(Uint8Array.of(8, privacyStyles.indexOf(style)));
    },
    receive(bytes: Uint8Array) {
      const current = privacyStyles[bytes[0]];
      const event = events[bytes[1]];
      if (
        !current ||
        !event ||
        (event === "locked" && current !== "off") ||
        (event === "lockFailed" && current === "off") ||
        (event === "applied" && current !== status.pending)
      ) {
        throw new Error("Invalid privacy screen status");
      }
      if (event === "applied") {
        remember(current);
      }
      status = {
        current,
        event,
        last: event === "applied" && current !== "off" ? current : status.last,
        pending:
          event === "applied" || event === "unavailable"
            ? undefined
            : status.pending,
      };
    },
  };
}
