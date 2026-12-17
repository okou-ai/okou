# @okouai/proxy

Caddy configuration used by `pnpm dev` in `turbo/`. The startup script runs
Caddy directly; this package has no scripts of its own.

| File               | Purpose                                                                                                                          |
| ------------------ | -------------------------------------------------------------------------------------------------------------------------------- |
| `Caddyfile.local`  | Serves `app.vm7.ai:8443` and `api.vm7.ai:8443` with the host mkcert certificate from `OKOU_DEV_CERT` and `OKOU_DEV_KEY`.         |
| `Caddyfile.tunnel` | Loopback ingress on port 3043 for the public development tunnel. Routes Pipe paths to the local Worker and blocks `/api/cron/*`. |
| `Caddyfile.full`   | Combines both for `pnpm dev --full`.                                                                                             |

See [CONTRIBUTING.md](../../../CONTRIBUTING.md#browser-on-the-host) for
certificate setup and the two startup modes.
