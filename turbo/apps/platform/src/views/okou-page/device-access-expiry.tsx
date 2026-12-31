import { useGet } from "ccstate-react";
import { accessExpiry$ } from "../../signals/remote-device-directory.ts";
import { now } from "../../lib/time.ts";

export function useDeviceAccessTime() {
  useGet(accessExpiry$);
  return now();
}
