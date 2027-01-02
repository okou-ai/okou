<h2 align="center">
  <a href="https://www.okou.ai/mcp">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://static.okou.io/web/assets/okou/brand/2026-10-09-rudy-final/logo-light.svg">
      <img src="https://static.okou.io/web/assets/okou/brand/2026-10-09-rudy-final/logo-dark.svg" alt="Okou" width="360">
    </picture>
  </a>
  <br><br>
  Any Agent. One MCP. Connect everything.
  <br><br>
  <p>
    <a href="https://deepwiki.com/okou-ai/okou"><img src="https://img.shields.io/badge/Ask-DeepWiki-blue" alt="Ask DeepWiki" /></a>
    <a href="https://github.com/okou-ai/okou/actions/workflows/turbo.yml?query=event%3Amerge_group"><img src="https://github.com/okou-ai/okou/actions/workflows/turbo.yml/badge.svg?event=merge_group" alt="CI" /></a>
    <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-black" alt="MIT License" /></a>
  </p>
</h2>

<p align="center">
  <a href="https://trendshift.io/repositories/19748" target="_blank"><img src="https://trendshift.io/api/badge/repositories/19748" alt="okou-ai%2Fokou | Trendshift" width="250" height="55"/></a>
</p>

<p align="center">
  Give <b>ChatGPT</b>, <b>Codex</b>, <b>Claude Code</b>, <b>Antigravity</b>, or any MCP client secure access to<br>
  <b>your computers</b>, <b>6,000+ apps</b>, and <b>cloud computers</b> through a single URL: <code>https://okou.ai/mcp</code>.
</p>

<p align="center">
  <a href="#quick-start"><b>Quick Start</b></a> ·
  <a href="https://www.okou.ai/mcp"><b>okou.ai/mcp</b></a> ·
  <a href="https://www.okou.ai/en/connectors"><b>6,000+ Connectors</b></a> ·
  <a href="https://www.okou.ai/en/docs"><b>Docs</b></a> ·
  <a href="https://www.okou.ai/en/security"><b>Security</b></a>
</p>

![Any Agent. One MCP. Connect everything. Okou MCP architecture connecting Codex, Claude Code, Antigravity, and any MCP client to your machines, 6,000+ apps, and cloud computers via https://okou.ai/mcp](.github/readme/mcp-architecture.png)

<p align="center">
  <a href="https://static.okou.io/platform/views/okou-page/assets/mcp/hero-demo-507346f61220.mp4">
    <img src="https://static.okou.io/platform/views/okou-page/assets/mcp/hero-demo-poster-88d106dfbf31.png" alt="Watch the Okou MCP interactive walkthrough" width="760" />
  </a>
  <br>
  <a href="https://static.okou.io/platform/views/okou-page/assets/mcp/hero-demo-507346f61220.mp4"><b>Watch the Okou MCP demo →</b></a>
</p>

⭐ **Star us on GitHub. It motivates us a lot!** ⭐

---

## Quick Start

Add Okou's single Streamable HTTP MCP endpoint (`https://okou.ai/mcp`) to your agent, then sign in with OAuth when prompted.

### ChatGPT (Official Plugin)

Open the [official Okou plugin in ChatGPT →](https://chatgpt.com/apps/okou/asdk_app_6ace0a42b1348191a565d8bb6a8d8ba7), click **Connect**, and sign in with your Okou account.

### Codex

```bash
codex mcp add okou --url https://okou.ai/mcp
```

### Claude Code

```bash
claude mcp add --transport http okou https://okou.ai/mcp
```

### Antigravity

```bash
agy mcp add --type http okou https://okou.ai/mcp
```

Then run `/mcp` in Antigravity and select `okou` to sign in.

### Cursor / Any MCP Client

Add `https://okou.ai/mcp` to your MCP config (for example `~/.cursor/mcp.json` or your IDE's MCP settings):

```json
{
  "mcpServers": {
    "okou": {
      "url": "https://okou.ai/mcp"
    }
  }
}
```

### Try your first prompt

Once connected, paste this into your agent:

> _Use Okou to list my computers. If none are online, help me connect one. Ask which computer to use before checking its operating system._

To enroll a Mac or Linux computer directly from its terminal:

```bash
curl -fsSL https://node.okou.ai | sh
```

See the [Okou Node setup guide →](https://www.okou.ai/en/docs/connectors/remote-access)

---

## What one MCP connects

### 1. Your Machines (Free, End-to-End Encrypted)

Connect your Mac or Linux computers once with `okou-node`. No SSH port forwarding, no VNC setup, no Tailscale ACLs.

- **Remote Terminal, Desktop, Files & Browser** on your own hardware, with your existing repos, toolchains, and credentials intact.
- **Agent sessions**: drive Codex, Claude Code, or Antigravity running on another machine.
- **Free and unlimited devices** for connecting your own computers.

### 2. 6,000+ Apps & Any API (Free, Zero Context Bloat)

Stop wiring up dozens of separate MCP servers and burning your context window on hundreds of unused tool schemas.

- **Dynamic discovery**: your agent searches the catalog (`connector_search`) and invokes only the APIs it needs (`connector_request`).
- **One OAuth flow**: GitHub, Slack, Linear, Figma, Vercel, Notion, Sentry, Airtable, Gmail, Google Calendar, HubSpot, and [6,000+ more connectors](https://www.okou.ai/en/connectors), plus custom connectors for internal APIs.
- Building a SaaS, API, or MCP server? [Submit an official connector →](mailto:support@okou.ai?subject=Connector%20submission)

### 3. Cloud & Always-on (Free 4C/8G Cloud Computer)

When you close your laptop or need work to keep running on a schedule, Okou extends the same setup into the cloud:

- **Free 4C/8G Cloud Computer** included to run parallel tasks without tying up your local machine.
- **Schedules & Triggers**: turn a repeatable task into an always-on workflow shared across your workspace.
- **Built-in Research Data & Channels**: reach Okou from web, Slack, Microsoft Teams, Discord, Telegram, iMessage, and WhatsApp.

| Capability | Pricing |
| --- | --- |
| Connect your own machines (`okou-node`) | **Free** |
| Connect your own SaaS accounts (6,000+ connectors) | **Free** |
| 4C/8G Cloud Computer | **Free** |
| Additional cloud compute, models, and research data | On demand ([Pricing →](https://www.okou.ai/en/pricing)) |

---

## Security & trust model

Giving an agent access to your machines and SaaS accounts requires strict boundaries. Okou enforces them in code, not prompts:

- **End-to-end encrypted device tunnels**: `okou-node` connects over end-to-end encrypted QUIC/Iroh tunnels so traffic stays private between endpoints.
- **Explicit human approval**: requesting Control or Network access to a device (`remote_request_access`) or authorizing a new connector returns an approval link you confirm before execution proceeds.
- **Short-lived, scoped permits**: local dialers bind a cryptographic challenge to one approved device and operation, so no long-lived personal API token is handed out.
- **Brokered OAuth**: third-party tokens are injected server-side by Okou; raw credentials are never exposed to the agent.
- **MIT open source**: audit the MCP gateway, `okou-node`, runner, and platform directly in this repository. Read the [Security overview](https://www.okou.ai/en/security) and [SECURITY.md](./SECURITY.md).

---

## Available MCP tools

Core tools exposed by `https://okou.ai/mcp` (see [`turbo/apps/api/src/signals/external/mcp-server.ts`](./turbo/apps/api/src/signals/external/mcp-server.ts)):

| Tool | Purpose |
| --- | --- |
| `remote_setup` | Install the outbound `okou-node` CLI for macOS/Linux and inspect authorization steps |
| `remote_enroll` | Enroll a new macOS or Linux host after ownership verification |
| `remote_list` | List devices, online status, capabilities, active grants, and pending approvals |
| `remote_request_access` | Request Control or Network access for a device and return an interactive approval URL |
| `remote_connect` | Exchange a local `okou-node` challenge for a short-lived permit on an approved device |
| `connector_search` | Search the 6,000+ connector catalog and retrieve slugs, account IDs, and setup links |
| `connector_request` | Call an approved HTTPS connector API by account ID without passing credentials |

---

## Repository layout

| Path | Description |
| --- | --- |
| [`turbo/apps/api`](./turbo/apps/api) | Backend API and Streamable HTTP MCP gateway (`https://okou.ai/mcp`) |
| [`turbo/apps/platform`](./turbo/apps/platform) | Web application and workspace UI |
| [`crates/okou-node`](./crates/okou-node) | Cross-platform Rust agent for end-to-end encrypted device connections |
| [`crates/runner`](./crates/runner) | Cloud sandbox runner and execution runtime |
| [`desktop/`](./desktop), [`ios/`](./ios), [`android/`](./android) | Native macOS, iOS, and Android apps |

---

## Contribute

See [CONTRIBUTING.md](./CONTRIBUTING.md) to set up a development environment.

<p><a href="./CONTRIBUTING.md">
  <img src="https://contrib.rocks/image?repo=okou-ai/okou" />
</a></p>

---

## License

Okou is licensed under the [MIT License](./LICENSE).

<p align="center">
  <a href="https://x.com/okou_ai"><img src="https://img.shields.io/badge/X-@okou__ai-000000?logo=x&logoColor=white" alt="X" /></a>
  <a href="https://www.linkedin.com/company/okou-ai/"><img src="https://img.shields.io/badge/LinkedIn-Okou-0A66C2?logo=linkedin&logoColor=white" alt="LinkedIn" /></a>
  <a href="https://www.youtube.com/@okou-ai"><img src="https://img.shields.io/badge/YouTube-@okou--ai-FF0000?logo=youtube&logoColor=white" alt="YouTube" /></a>
  <a href="https://www.instagram.com/okou_ai/"><img src="https://img.shields.io/badge/Instagram-@okou__ai-E4405F?logo=instagram&logoColor=white" alt="Instagram" /></a>
  <a href="https://www.reddit.com/r/AgentTeammates/"><img src="https://img.shields.io/badge/Reddit-r%2FAgentTeammates-FF4500?logo=reddit&logoColor=white" alt="Reddit" /></a>
</p>
