import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  accessExpiry$,
  accessExpiryRef$,
  nextAccessExpiry$,
} from "../../signals/remote-device-directory.ts";
import { now } from "../../lib/time.ts";

export function useDeviceAccessTime() {
  useGet(accessExpiry$);
  return now();
}

export function DeviceAccessExpiry() {
  const deadline = useLastResolved(nextAccessExpiry$);
  const mount = useSet(accessExpiryRef$);
  return deadline ? (
    <span
      hidden
      ref={(element) => {
        return mount(element, deadline);
      }}
    />
  ) : null;
}
