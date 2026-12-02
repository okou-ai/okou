import { env } from "./env";
export function apiBackendUrl(): string {
  return env("OKOU_API_BACKEND_URL");
}
