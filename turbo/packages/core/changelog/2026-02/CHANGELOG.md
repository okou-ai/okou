# Changelog - 2026-02

[Current changelog](../../CHANGELOG.md)

## [8.20.0](https://github.com/vm0-ai/vm0/compare/core-v8.19.0...core-v8.20.0) (2026-02-28)


### Features

* **connectors:** add self-hosted slack connector ([#3281](https://github.com/vm0-ai/vm0/issues/3281)) ([13e92fd](https://github.com/vm0-ai/vm0/commit/13e92fde8468324ca7502fa8ded5eb60179eba05)), closes [#3279](https://github.com/vm0-ai/vm0/issues/3279)

## [8.19.0](https://github.com/vm0-ai/vm0/compare/core-v8.18.1...core-v8.19.0) (2026-02-23)


### Features

* **platform:** add editable agent name and skills multi-select to config dialog ([#3216](https://github.com/vm0-ai/vm0/issues/3216)) ([50fc6f3](https://github.com/vm0-ai/vm0/commit/50fc6f3fc03d6595b9ee326df2dd88a1697eb837))

## [8.18.1](https://github.com/vm0-ai/vm0/compare/core-v8.18.0...core-v8.18.1) (2026-02-22)


### Bug Fixes

* **api:** use framework-based filename lookup in instructions api ([#3192](https://github.com/vm0-ai/vm0/issues/3192)) ([607608a](https://github.com/vm0-ai/vm0/commit/607608aa76b4237e2692dec598318a614e44ac02))

## [8.18.0](https://github.com/vm0-ai/vm0/compare/core-v8.17.0...core-v8.18.0) (2026-02-18)


### Features

* **cli:** add computer connector support ([#3124](https://github.com/vm0-ai/vm0/issues/3124)) ([a950821](https://github.com/vm0-ai/vm0/commit/a9508213014337b0a4a7effb4756ed7056e3cb0f))

## [8.17.0](https://github.com/vm0-ai/vm0/compare/core-v8.16.1...core-v8.17.0) (2026-02-17)


### Features

* use ngrok reserved domains for computer connector ([#3116](https://github.com/vm0-ai/vm0/issues/3116)) ([7e30f2c](https://github.com/vm0-ai/vm0/commit/7e30f2c83f7fb4f82dd0b1e9aed38267ca5919f9))

## [8.16.1](https://github.com/vm0-ai/vm0/compare/core-v8.16.0...core-v8.16.1) (2026-02-17)


### Bug Fixes

* remove nango integration and simplify oauth flow ([#3105](https://github.com/vm0-ai/vm0/issues/3105)) ([a1c601e](https://github.com/vm0-ai/vm0/commit/a1c601e2217456d16b1e34de0a41fe61a0026e7a))

## [8.16.0](https://github.com/vm0-ai/vm0/compare/core-v8.15.0...core-v8.16.0) (2026-02-16)


### Features

* add gmail connector with nango platform integration ([#3065](https://github.com/vm0-ai/vm0/issues/3065)) ([d43dfe1](https://github.com/vm0-ai/vm0/commit/d43dfe1a5a868c8413ffd2b8a250d48dafc791cb))

## [8.15.0](https://github.com/vm0-ai/vm0/compare/core-v8.14.0...core-v8.15.0) (2026-02-13)


### Features

* **platform:** add agent detail page with feature flag gating ([#2998](https://github.com/vm0-ai/vm0/issues/2998)) ([5386de0](https://github.com/vm0-ai/vm0/commit/5386de0662eb2a85e69040788e2ca08e7f976cba))

## [8.14.0](https://github.com/vm0-ai/vm0/compare/core-v8.13.0...core-v8.14.0) (2026-02-13)


### Features

* **api:** add backend support for agent detail page ([#2979](https://github.com/vm0-ai/vm0/issues/2979)) ([4103d8f](https://github.com/vm0-ai/vm0/commit/4103d8f66ccc9546bccc67454d139b8d1de04599))

## [8.13.0](https://github.com/vm0-ai/vm0/compare/core-v8.12.0...core-v8.13.0) (2026-02-12)


### Features

* add computer connector api for authenticated local tunneling via ngrok ([#2937](https://github.com/vm0-ai/vm0/issues/2937)) ([4f3fc4e](https://github.com/vm0-ai/vm0/commit/4f3fc4ebf137409a30b85b5882634a6bb8846836))

## [8.12.0](https://github.com/vm0-ai/vm0/compare/core-v8.11.0...core-v8.12.0) (2026-02-12)


### Features

* add notify-slack preference to gate slack schedule notifications ([#2945](https://github.com/vm0-ai/vm0/issues/2945)) ([a0058e6](https://github.com/vm0-ai/vm0/commit/a0058e6d2c2a7f6c4d20c78a287488ba843cce02))

## [8.11.0](https://github.com/vm0-ai/vm0/compare/core-v8.10.0...core-v8.11.0) (2026-02-12)


### Features

* **email:** add email notifications and reply-to-continue via Resend ([#2836](https://github.com/vm0-ai/vm0/issues/2836)) ([fd6aa4c](https://github.com/vm0-ai/vm0/commit/fd6aa4c032a84f25e8c6a8cf4ba4cef5ff070bd9))
* **storage:** add optional volume support for graceful degradation ([#2929](https://github.com/vm0-ai/vm0/issues/2929)) ([fd052a4](https://github.com/vm0-ai/vm0/commit/fd052a4fef4b2157bb1b1a7a2a0eaccffa6ff262))

## [8.10.0](https://github.com/vm0-ai/vm0/compare/core-v8.9.0...core-v8.10.0) (2026-02-12)


### Features

* allow users to set timezone preference for sandbox and scheduling ([#2866](https://github.com/vm0-ai/vm0/issues/2866)) ([89437c7](https://github.com/vm0-ai/vm0/commit/89437c733b4e34eee46009b20c99f455c5963289))
* **core:** add glm-5 model and fix model id casing ([#2889](https://github.com/vm0-ai/vm0/issues/2889)) ([f7dff90](https://github.com/vm0-ai/vm0/commit/f7dff9098110a983c8bf6c15740fa01010f09f5b)), closes [#2883](https://github.com/vm0-ai/vm0/issues/2883)

## [8.9.0](https://github.com/vm0-ai/vm0/compare/core-v8.8.0...core-v8.9.0) (2026-02-10)


### Features

* **cli:** add agent delete command ([#2767](https://github.com/vm0-ai/vm0/issues/2767)) ([11d555a](https://github.com/vm0-ai/vm0/commit/11d555ad5432a9893ddc37e55f89a58e7dd5657c))

## [8.8.0](https://github.com/vm0-ai/vm0/compare/core-v8.7.1...core-v8.8.0) (2026-02-10)


### Features

* **cli:** add --check-env flag to vm0 run commands ([#2760](https://github.com/vm0-ai/vm0/issues/2760)) ([f6711e0](https://github.com/vm0-ai/vm0/commit/f6711e0d047aa872c76f97c8cfaf1257d2f35fb0))
* **web:** add Notion OAuth connector support ([#2738](https://github.com/vm0-ai/vm0/issues/2738)) ([a201b5d](https://github.com/vm0-ai/vm0/commit/a201b5d7ffdd081b4a9f299297bad0e06fa890b1))

## [8.7.1](https://github.com/vm0-ai/vm0/compare/core-v8.7.0...core-v8.7.1) (2026-02-10)


### Bug Fixes

* exclude connector-provided secrets from missing-secrets checks ([#2752](https://github.com/vm0-ai/vm0/issues/2752)) ([3dc98d4](https://github.com/vm0-ai/vm0/commit/3dc98d47451a2084b50a9a6ebce2f2ccb31d2833)), closes [#2747](https://github.com/vm0-ai/vm0/issues/2747)

## [8.7.0](https://github.com/vm0-ai/vm0/compare/core-v8.6.1...core-v8.7.0) (2026-02-10)


### Features

* **vsock:** add environment variable support to exec/spawn_watch ([#2736](https://github.com/vm0-ai/vm0/issues/2736)) ([6f93486](https://github.com/vm0-ai/vm0/commit/6f9348601ae5736e20a8c32a2064ac394a70e70b))

## [8.6.1](https://github.com/vm0-ai/vm0/compare/core-v8.6.0...core-v8.6.1) (2026-02-09)


### Bug Fixes

* **web:** disable json query to fix flaky ambiguous-prefix test ([#2701](https://github.com/vm0-ai/vm0/issues/2701)) ([a5f8e8a](https://github.com/vm0-ai/vm0/commit/a5f8e8a375a3a84c46518780201b66f75ea845a3))

## [8.6.0](https://github.com/vm0-ai/vm0/compare/core-v8.5.1...core-v8.6.0) (2026-02-09)


### Features

* **cli:** add filtering options to run list command ([#2646](https://github.com/vm0-ai/vm0/issues/2646)) ([73c3509](https://github.com/vm0-ai/vm0/commit/73c3509380b5038eb5b97df6ab50106d41ea7358))

## [8.5.1](https://github.com/vm0-ai/vm0/compare/core-v8.5.0...core-v8.5.1) (2026-02-09)


### Bug Fixes

* **sandbox:** remove prompt content from agent execution logs ([#2653](https://github.com/vm0-ai/vm0/issues/2653)) ([cfc8b2d](https://github.com/vm0-ai/vm0/commit/cfc8b2dfecb0120d3e83bb0b7568e0b9916b3414))

## [8.5.0](https://github.com/vm0-ai/vm0/compare/core-v8.4.2...core-v8.5.0) (2026-02-09)


### Features

* **cli:** show connector-derived secret names in secret list ([#2602](https://github.com/vm0-ai/vm0/issues/2602)) ([877a318](https://github.com/vm0-ai/vm0/commit/877a31858cf10b7d3d6060d6e10e606c22cd2a83)), closes [#2601](https://github.com/vm0-ai/vm0/issues/2601)

## [8.4.2](https://github.com/vm0-ai/vm0/compare/core-v8.4.1...core-v8.4.2) (2026-02-07)


### Bug Fixes

* **web:** inject connector secrets into agent execution environment ([#2584](https://github.com/vm0-ai/vm0/issues/2584)) ([f483b5b](https://github.com/vm0-ai/vm0/commit/f483b5b0c0c94e45a149f99b8f108c3fc74399a4))

## [8.4.1](https://github.com/vm0-ai/vm0/compare/core-v8.4.0...core-v8.4.1) (2026-02-07)


### Bug Fixes

* **schedule:** validate secrets/vars against platform tables ([#2558](https://github.com/vm0-ai/vm0/issues/2558)) ([f19d550](https://github.com/vm0-ai/vm0/commit/f19d5506e61f16536bf163e5884266d31326fe40))

## [8.4.0](https://github.com/vm0-ai/vm0/compare/core-v8.3.0...core-v8.4.0) (2026-02-07)


### Features

* **connector:** implement github oauth connector with cli support ([#2446](https://github.com/vm0-ai/vm0/issues/2446)) ([c12c97a](https://github.com/vm0-ai/vm0/commit/c12c97a2af0b74d8bdfd452e2cbe7000f9e24f34))

## [8.3.0](https://github.com/vm0-ai/vm0/compare/core-v8.2.2...core-v8.3.0) (2026-02-07)


### Features

* **web:** add server-side github compose api ([#2473](https://github.com/vm0-ai/vm0/issues/2473)) ([9ab1f23](https://github.com/vm0-ai/vm0/commit/9ab1f2344f11086fd0f4c30036d04c72fab61b68))

## [8.2.2](https://github.com/vm0-ai/vm0/compare/core-v8.2.1...core-v8.2.2) (2026-02-06)


### Bug Fixes

* **docs:** update aws bedrock setup guide url ([#2495](https://github.com/vm0-ai/vm0/issues/2495)) ([8026a4a](https://github.com/vm0-ai/vm0/commit/8026a4a185ebea25738d580ebe8cda5ea067d59e))

## [8.2.1](https://github.com/vm0-ai/vm0/compare/core-v8.2.0...core-v8.2.1) (2026-02-06)


### Bug Fixes

* **cli:** support repository root GitHub URLs in vm0 compose ([#2427](https://github.com/vm0-ai/vm0/issues/2427)) ([6c0ba38](https://github.com/vm0-ai/vm0/commit/6c0ba385bdca8a63d1bff03840d0595150d78cd4)), closes [#2423](https://github.com/vm0-ai/vm0/issues/2423)
* **core:** handle trailing slashes in GitHub URL parsing ([#2459](https://github.com/vm0-ai/vm0/issues/2459)) ([10226c7](https://github.com/vm0-ai/vm0/commit/10226c74372cfd3a9e9f08295ad086c41e80acc7)), closes [#2455](https://github.com/vm0-ai/vm0/issues/2455)

## [8.2.0](https://github.com/vm0-ai/vm0/compare/core-v8.1.0...core-v8.2.0) (2026-02-04)


### Features

* **cli:** add vm0 variable command for server-side variable storage ([#2344](https://github.com/vm0-ai/vm0/issues/2344)) ([6831866](https://github.com/vm0-ai/vm0/commit/6831866c271e5b711fa979c1deef56c1ab9bd2a4))

## [8.1.0](https://github.com/vm0-ai/vm0/compare/core-v8.0.0...core-v8.1.0) (2026-02-04)


### Features

* **model-provider:** add Azure Foundry support ([#2317](https://github.com/vm0-ai/vm0/issues/2317)) ([7926adb](https://github.com/vm0-ai/vm0/commit/7926adb0a34c25277b49c9d0bea263c5737f959d)), closes [#2310](https://github.com/vm0-ai/vm0/issues/2310)

## [8.0.0](https://github.com/vm0-ai/vm0/compare/core-v7.15.0...core-v8.0.0) (2026-02-04)


### ⚠ BREAKING CHANGES

* **e2b:** The :dev tag is no longer supported for system images. Use vm0/claude-code or vm0/codex without tag (defaults to :latest).

### Code Refactoring

* **e2b:** remove -dev suffix and hardcode template names ([#2306](https://github.com/vm0-ai/vm0/issues/2306)) ([f2aaf5b](https://github.com/vm0-ai/vm0/commit/f2aaf5b734c6799e841c596bdcaa18c86e3cbb0d))

## [7.15.0](https://github.com/vm0-ai/vm0/compare/core-v7.14.0...core-v7.15.0) (2026-02-04)


### Features

* add /api/secrets endpoints for credential-to-secret migration (Phase 1) ([#2293](https://github.com/vm0-ai/vm0/issues/2293)) ([0954347](https://github.com/vm0-ai/vm0/commit/0954347e24a495d40b4ad0b28afb7c338e56ee6c))
* **model-provider:** add Z.AI (GLM) support ([#2291](https://github.com/vm0-ai/vm0/issues/2291)) ([a4a0df9](https://github.com/vm0-ai/vm0/commit/a4a0df92c63461c0e957b80eb2f79d4cfa83889b)), closes [#2283](https://github.com/vm0-ai/vm0/issues/2283)

## [7.14.0](https://github.com/vm0-ai/vm0/compare/core-v7.13.0...core-v7.14.0) (2026-02-04)


### Features

* **model-provider:** add deepseek api key support and simplify provider labels ([#2276](https://github.com/vm0-ai/vm0/issues/2276)) ([1fcd190](https://github.com/vm0-ai/vm0/commit/1fcd190fe8d95dc141001f911442b8f2b592c7d0)), closes [#2262](https://github.com/vm0-ai/vm0/issues/2262)

## [7.13.0](https://github.com/vm0-ai/vm0/compare/core-v7.12.0...core-v7.13.0) (2026-02-03)


### Features

* **core:** enable platform agents feature switch by default ([#2256](https://github.com/vm0-ai/vm0/issues/2256)) ([8a4ada4](https://github.com/vm0-ai/vm0/commit/8a4ada42ae4bf965cb626bd87cbd4e4bb0d99e61))

## [7.12.0](https://github.com/vm0-ai/vm0/compare/core-v7.11.0...core-v7.12.0) (2026-02-03)


### Features

* **model-provider:** add aws bedrock support with multi-auth provider architecture ([#2214](https://github.com/vm0-ai/vm0/issues/2214)) ([8009acf](https://github.com/vm0-ai/vm0/commit/8009acf84785e70aaf63f47e23358184d6058c22))

## [7.11.0](https://github.com/vm0-ai/vm0/compare/core-v7.10.0...core-v7.11.0) (2026-02-03)


### Features

* **web:** add llm chat api using openrouter sdk ([#2195](https://github.com/vm0-ai/vm0/issues/2195)) ([d0368a2](https://github.com/vm0-ai/vm0/commit/d0368a28c662fbc4894704a733c05f778c502aac))

## [7.10.0](https://github.com/vm0-ai/vm0/compare/core-v7.9.0...core-v7.10.0) (2026-02-03)


### Features

* **platform:** add session id and framework fields to logs list response ([#2208](https://github.com/vm0-ai/vm0/issues/2208)) ([8a55eca](https://github.com/vm0-ai/vm0/commit/8a55eca92e46080d248160cbba8eebdf40769750))

## [7.9.0](https://github.com/vm0-ai/vm0/compare/core-v7.8.0...core-v7.9.0) (2026-02-03)


### Features

* add minimax-api-key model provider ([#2178](https://github.com/vm0-ai/vm0/issues/2178)) ([4176dbc](https://github.com/vm0-ai/vm0/commit/4176dbc3af4a1836cc4758d58d51e29e2f8feccc))
* **cli:** improve model-provider setup ux with configuration status ([#2182](https://github.com/vm0-ai/vm0/issues/2182)) ([6c6617d](https://github.com/vm0-ai/vm0/commit/6c6617d5014ae86861df99488e64b577ee94ef26))
* **core:** add openrouter-api-key model provider with auto routing ([#2151](https://github.com/vm0-ai/vm0/issues/2151)) ([861d7dc](https://github.com/vm0-ai/vm0/commit/861d7dcee779d4d0082e3b9f7deed67e1d429c02))


### Performance Improvements

* **platform:** include basic log info in logs list API response ([#2165](https://github.com/vm0-ai/vm0/issues/2165)) ([1a4d4c5](https://github.com/vm0-ai/vm0/commit/1a4d4c51171bf1f08df6d305dd9dce488d8c652f))

## [7.8.0](https://github.com/vm0-ai/vm0/compare/core-v7.7.0...core-v7.8.0) (2026-02-02)


### Features

* add moonshot-api-key provider with credential mapping and model selection ([#2110](https://github.com/vm0-ai/vm0/issues/2110)) ([88f8f9d](https://github.com/vm0-ai/vm0/commit/88f8f9d369529752eac68eec426153d8b82ab5fc))

## [7.7.0](https://github.com/vm0-ai/vm0/compare/core-v7.6.1...core-v7.7.0) (2026-02-02)


### Features

* **schedule:** retry scheduled runs on concurrency limit ([#2008](https://github.com/vm0-ai/vm0/issues/2008)) ([0f86346](https://github.com/vm0-ai/vm0/commit/0f8634676633bd9f1f6ab061b122cd5e1e39a065))

## [7.6.1](https://github.com/vm0-ai/vm0/compare/core-v7.6.0...core-v7.6.1) (2026-02-01)


### Bug Fixes

* **runner:** ensure proper cleanup and metrics collection ([#2088](https://github.com/vm0-ai/vm0/issues/2088)) ([a2c825e](https://github.com/vm0-ai/vm0/commit/a2c825e2bf76e4226c4428778617d5bd54a1936f))

## [7.6.0](https://github.com/vm0-ai/vm0/compare/core-v7.5.0...core-v7.6.0) (2026-02-01)


### Features

* **cli:** release onboard banner update ([#2084](https://github.com/vm0-ai/vm0/issues/2084)) ([402820c](https://github.com/vm0-ai/vm0/commit/402820cbeabed134c3a757d4c8400037fce4c427))
