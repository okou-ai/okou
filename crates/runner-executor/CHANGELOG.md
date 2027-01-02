# Changelog

## [0.42.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.41.0...runner-executor-v0.42.0) (2027-01-02)


### Features

* resume grok sessions across home reuse and cold restore ([#62292](https://github.com/okou-ai/okou/issues/62292)) ([3140c57](https://github.com/okou-ai/okou/commit/3140c572ca758f717c7f909119a7d6bff8d0c15f))

## [0.41.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.40.0...runner-executor-v0.41.0) (2027-01-02)


### Features

* **runner:** run grok as the primary chat agent over acp ([#62253](https://github.com/okou-ai/okou/issues/62253)) ([3e9b50e](https://github.com/okou-ai/okou/commit/3e9b50ef103b2fe40b2ccee76a305d5b3642a5da))

## [0.40.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.18...runner-executor-v0.40.0) (2027-01-02)


### Features

* **runner:** pin grok build and bind direct cli requests to the run account ([#62171](https://github.com/okou-ai/okou/issues/62171)) ([43f31cc](https://github.com/okou-ai/okou/commit/43f31ccf6f15448259e292337cdb149b4d04037f))

## [0.39.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.17...runner-executor-v0.39.18) (2027-01-01)

## [0.39.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.16...runner-executor-v0.39.17) (2027-01-01)


### Performance Improvements

* **crates:** deduplicate netlink/walkdir and slim runner build-deps ([#62025](https://github.com/okou-ai/okou/issues/62025)) ([0be30f2](https://github.com/okou-ai/okou/commit/0be30f294496b88edbd809d5c561ddcb106d6573))

## [0.39.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.15...runner-executor-v0.39.16) (2026-12-31)


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))

## [0.39.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.14...runner-executor-v0.39.15) (2026-12-31)


### Bug Fixes

* **runner:** skip real subscription requests for mock codex ([#61716](https://github.com/okou-ai/okou/issues/61716)) ([33d385f](https://github.com/okou-ai/okou/commit/33d385fd7d51514c9c2e648e326c7ef4d54bc4b3))

## [0.39.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.13...runner-executor-v0.39.14) (2026-12-31)

## [0.39.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.12...runner-executor-v0.39.13) (2026-12-30)

## [0.39.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.11...runner-executor-v0.39.12) (2026-12-30)


### Performance Improvements

* **runner:** queue ordinary guest telemetry rpc batches asynchronously ([#61320](https://github.com/okou-ai/okou/issues/61320)) ([a9112b6](https://github.com/okou-ai/okou/commit/a9112b6b02ed6f432fd5db59d72ef4b1c8259c7d))

## [0.39.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.10...runner-executor-v0.39.11) (2026-12-29)


### Bug Fixes

* **runner:** preserve home continuity across rolling upgrades ([#61128](https://github.com/okou-ai/okou/issues/61128)) ([f9e2608](https://github.com/okou-ai/okou/commit/f9e260803bd695c8d37a55e986cc3ded3284ed1a))

## [0.39.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.9...runner-executor-v0.39.10) (2026-12-29)


### Refactoring

* **api:** retire the runner group realtime token endpoint ([#60861](https://github.com/okou-ai/okou/issues/60861)) ([114f3ac](https://github.com/okou-ai/okou/commit/114f3ac37fef8409866d7aa157ff20be0d837327))

## [0.39.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.8...runner-executor-v0.39.9) (2026-12-29)


### Performance Improvements

* **runner:** measure host cleanup before home handoff ([#60888](https://github.com/okou-ai/okou/issues/60888)) ([75edc46](https://github.com/okou-ai/okou/commit/75edc46db5b56fafe5e9afa45a760af02427f1cc))

## [0.39.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.7...runner-executor-v0.39.8) (2026-12-29)

## [0.39.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.6...runner-executor-v0.39.7) (2026-12-29)


### Refactoring

* **runner:** retire the ably group control subscription ([#60758](https://github.com/okou-ai/okou/issues/60758)) ([c2ed21c](https://github.com/okou-ai/okou/commit/c2ed21cc4fcab3875706513ccea7ac8d51b03e3e))

## [0.39.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.5...runner-executor-v0.39.6) (2026-12-28)

## [0.39.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.4...runner-executor-v0.39.5) (2026-12-28)

## [0.39.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.3...runner-executor-v0.39.4) (2026-12-28)


### Bug Fixes

* **runner:** keep completion independent of telemetry and avoid replaying uncertain batches ([#60493](https://github.com/okou-ai/okou/issues/60493)) ([6325673](https://github.com/okou-ai/okou/commit/6325673c16abb1e680f9d6430c3e16b55a0547e0))

## [0.39.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.2...runner-executor-v0.39.3) (2026-12-28)


### Bug Fixes

* **runner:** retain antigravity failure evidence in execution telemetry ([#60485](https://github.com/okou-ai/okou/issues/60485)) ([07aaa38](https://github.com/okou-ai/okou/commit/07aaa38a22e6c6044269fb2febff5a7fd07cb6ea))

## [0.39.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.1...runner-executor-v0.39.2) (2026-12-25)


### Bug Fixes

* **runner:** preserve guest failure diagnostics off home and align terminal logs ([#59669](https://github.com/okou-ai/okou/issues/59669)) ([a637d1f](https://github.com/okou-ai/okou/commit/a637d1f79b641711c700048cd35bc234c704d9a7))

## [0.39.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.39.0...runner-executor-v0.39.1) (2026-12-25)

## [0.39.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.15...runner-executor-v0.39.0) (2026-12-24)


### Features

* **runner:** record and upload network details only for debug runs ([#59458](https://github.com/okou-ai/okou/issues/59458)) ([3c14bf8](https://github.com/okou-ai/okou/commit/3c14bf803f9fcd7f27e6f276c9112740323bd665))

## [0.38.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.14...runner-executor-v0.38.15) (2026-12-24)


### Refactoring

* **runner:** decouple per-run traffic totals from network log delivery ([#59393](https://github.com/okou-ai/okou/issues/59393)) ([105c845](https://github.com/okou-ai/okou/commit/105c845718e79f4f6924887dc5a2897340579afe))

## [0.38.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.13...runner-executor-v0.38.14) (2026-12-24)


### Bug Fixes

* restrict run context snapshots to debug runs ([#59233](https://github.com/okou-ai/okou/issues/59233)) ([0333362](https://github.com/okou-ai/okou/commit/033336277faeafcdde31ab44cfe0b24472aa30f5))

## [0.38.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.12...runner-executor-v0.38.13) (2026-12-24)

## [0.38.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.11...runner-executor-v0.38.12) (2026-12-23)


### Refactoring

* **runner:** decouple runtime behavior from network logs ([#59066](https://github.com/okou-ai/okou/issues/59066)) ([c44461b](https://github.com/okou-ai/okou/commit/c44461b513a4e651de7d48ba8d188915f5162da5))

## [0.38.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.10...runner-executor-v0.38.11) (2026-12-23)


### Refactoring

* **runner:** remove http header and body capture from network logs ([#58978](https://github.com/okou-ai/okou/issues/58978)) ([371bd82](https://github.com/okou-ai/okou/commit/371bd82682bd6faf4f44267b83af02f34b3250d6))

## [0.38.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.9...runner-executor-v0.38.10) (2026-12-23)


### Bug Fixes

* **runner:** recover antigravity inference after an upstream 401 ([#58854](https://github.com/okou-ai/okou/issues/58854)) ([906a2ea](https://github.com/okou-ai/okou/commit/906a2eaa4078624d996757ac4b8013a7c83d7c3b))

## [0.38.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.8...runner-executor-v0.38.9) (2026-12-23)

## [0.38.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.7...runner-executor-v0.38.8) (2026-12-22)

## [0.38.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.6...runner-executor-v0.38.7) (2026-12-22)

## [0.38.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.5...runner-executor-v0.38.6) (2026-12-22)


### Bug Fixes

* **runner:** preserve sandbox dns and confirmed agent oom failure reasons ([#58423](https://github.com/okou-ai/okou/issues/58423)) ([e3850b6](https://github.com/okou-ai/okou/commit/e3850b68f289813fabbea1a7502673ca9043056f)) [#58416](https://github.com/okou-ai/okou/issues/58416)

## [0.38.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.4...runner-executor-v0.38.5) (2026-12-22)

## [0.38.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.3...runner-executor-v0.38.4) (2026-12-22)

## [0.38.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.2...runner-executor-v0.38.3) (2026-12-21)


### Bug Fixes

* **runner:** keep guest telemetry available during cooperative cancellation ([#58221](https://github.com/okou-ai/okou/issues/58221)) ([95102ce](https://github.com/okou-ai/okou/commit/95102cee073e7d231cbd2cda6d14b82c3f292f74))


### Refactoring

* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))

## [0.38.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.1...runner-executor-v0.38.2) (2026-12-21)

## [0.38.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.38.0...runner-executor-v0.38.1) (2026-12-21)

## [0.38.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.8...runner-executor-v0.38.0) (2026-12-20)


### Features

* **runner:** restore the previous session in a fresh guest after local reuse misses ([#57998](https://github.com/okou-ai/okou/issues/57998)) ([cfa43e5](https://github.com/okou-ai/okou/commit/cfa43e5f8e08c591248425673d04e647f5532181))

## [0.37.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.7...runner-executor-v0.37.8) (2026-12-20)

## [0.37.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.6...runner-executor-v0.37.7) (2026-12-20)

## [0.37.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.5...runner-executor-v0.37.6) (2026-12-20)

## [0.37.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.4...runner-executor-v0.37.5) (2026-12-20)

## [0.37.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.3...runner-executor-v0.37.4) (2026-12-20)


### Refactoring

* **runner:** retire startup template mounts ([#57875](https://github.com/okou-ai/okou/issues/57875)) ([af97cf4](https://github.com/okou-ai/okou/commit/af97cf49bb11b021e84d9dda68a16e32c9c92a76))

## [0.37.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.2...runner-executor-v0.37.3) (2026-12-19)

## [0.37.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.1...runner-executor-v0.37.2) (2026-12-19)


### Refactoring

* unify connector, budget and web image reminders under inner voice ([#57794](https://github.com/okou-ai/okou/issues/57794)) ([4102b98](https://github.com/okou-ai/okou/commit/4102b983fa404f1beea8dd09463305e03b13094b))


### Performance Improvements

* **runner:** deliver guest and runner telemetry directly to axiom ([#57792](https://github.com/okou-ai/okou/issues/57792)) ([5716c0c](https://github.com/okou-ai/okou/commit/5716c0c47eeeb119f6572c2333a6e5fb75fc9409))

## [0.37.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.37.0...runner-executor-v0.37.1) (2026-12-18)

## [0.37.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.36.3...runner-executor-v0.37.0) (2026-12-18)


### Features

* **runner:** measure latency to the first llm request ([#57540](https://github.com/okou-ai/okou/issues/57540)) ([317ff6f](https://github.com/okou-ai/okou/commit/317ff6f6e9c012ad0d92a55e1fc50b9008d65d57))

## [0.36.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.36.2...runner-executor-v0.36.3) (2026-12-18)

## [0.36.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.36.1...runner-executor-v0.36.2) (2026-12-17)


### Bug Fixes

* **runner:** defer and classify antigravity local firewall auth failures ([#57352](https://github.com/okou-ai/okou/issues/57352)) ([1b1022b](https://github.com/okou-ai/okou/commit/1b1022bdd1de3e666a2534cb338b2df6838158ec))

## [0.36.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.36.0...runner-executor-v0.36.1) (2026-12-17)

## [0.36.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.8...runner-executor-v0.36.0) (2026-12-17)


### Features

* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* **runner:** recover the current session when the guest home stays full ([#57196](https://github.com/okou-ai/okou/issues/57196)) ([cd07a2b](https://github.com/okou-ai/okou/commit/cd07a2b5c59af83b9b55d7d82aaf208937cf1d3f))

## [0.35.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.7...runner-executor-v0.35.8) (2026-12-17)

## [0.35.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.6...runner-executor-v0.35.7) (2026-12-16)


### Refactoring

* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))

## [0.35.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.5...runner-executor-v0.35.6) (2026-12-16)


### Refactoring

* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))

## [0.35.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.4...runner-executor-v0.35.5) (2026-12-16)

## [0.35.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.3...runner-executor-v0.35.4) (2026-12-16)

## [0.35.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.2...runner-executor-v0.35.3) (2026-12-16)


### Refactoring

* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))

## [0.35.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.1...runner-executor-v0.35.2) (2026-12-16)

## [0.35.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.35.0...runner-executor-v0.35.1) (2026-12-16)

## [0.35.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.34.0...runner-executor-v0.35.0) (2026-12-16)


### Features

* collect claude code subscription usage in sandbox ([#56803](https://github.com/okou-ai/okou/issues/56803)) ([46b48aa](https://github.com/okou-ai/okou/commit/46b48aa8afe28d209206aa19a5b0ddfc9ff38437))

## [0.34.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.33.1...runner-executor-v0.34.0) (2026-12-15)


### Features

* collect antigravity subscription quota and plan in both sandbox paths ([#56744](https://github.com/okou-ai/okou/issues/56744)) ([ef88132](https://github.com/okou-ai/okou/commit/ef88132b65929bae7287a692543bc8d271123eea))

## [0.33.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.33.0...runner-executor-v0.33.1) (2026-12-15)


### Bug Fixes

* **runner:** restore and validate all gzip members in storage archives ([#56729](https://github.com/okou-ai/okou/issues/56729)) ([1f1e0d1](https://github.com/okou-ai/okou/commit/1f1e0d1994bed8145efa5d9549de68b6a76e3ff8))


### Refactoring

* **runner:** drop shell-era stderr capture from agent launches ([#56722](https://github.com/okou-ai/okou/issues/56722)) ([93813b7](https://github.com/okou-ai/okou/commit/93813b791ccc9baf0858630cbeee880e50263a7c))
* **rust:** return typed failures from guest instruction application ([#56723](https://github.com/okou-ai/okou/issues/56723)) ([3ef858d](https://github.com/okou-ai/okou/commit/3ef858d14d422aca48637d0e46b4e880ab142bb4))

## [0.33.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.15...runner-executor-v0.33.0) (2026-12-15)


### Features

* collect codex quota and plan in the running sandbox ([#56281](https://github.com/okou-ai/okou/issues/56281)) ([0c7d3c7](https://github.com/okou-ai/okou/commit/0c7d3c78bb08cfa6ae9509993aa8cca7848d85d6))

## [0.32.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.14...runner-executor-v0.32.15) (2026-12-15)

## [0.32.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.13...runner-executor-v0.32.14) (2026-12-15)


### Bug Fixes

* **antigravity:** classify unknown model rejections and retain bounded failure evidence ([#56510](https://github.com/okou-ai/okou/issues/56510)) ([49d66ee](https://github.com/okou-ai/okou/commit/49d66ee7cf9edb3d0301143916769a25c1f2e604))

## [0.32.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.12...runner-executor-v0.32.13) (2026-12-15)

## [0.32.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.11...runner-executor-v0.32.12) (2026-12-15)

## [0.32.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.10...runner-executor-v0.32.11) (2026-12-14)

## [0.32.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.9...runner-executor-v0.32.10) (2026-12-14)

## [0.32.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.8...runner-executor-v0.32.9) (2026-12-14)

## [0.32.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.7...runner-executor-v0.32.8) (2026-12-14)


### Performance Improvements

* **runner:** execute disjoint storage batches concurrently in guest ([#56139](https://github.com/okou-ai/okou/issues/56139)) ([783baac](https://github.com/okou-ai/okou/commit/783baac1eae2e05f0c332500afde8ebb9af819dd))

## [0.32.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.6...runner-executor-v0.32.7) (2026-12-13)

## [0.32.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.5...runner-executor-v0.32.6) (2026-12-13)

## [0.32.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.4...runner-executor-v0.32.5) (2026-12-13)

## [0.32.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.3...runner-executor-v0.32.4) (2026-12-13)

## [0.32.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.2...runner-executor-v0.32.3) (2026-12-13)

## [0.32.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.1...runner-executor-v0.32.2) (2026-12-13)


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))

## [0.32.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.32.0...runner-executor-v0.32.1) (2026-12-13)

## [0.32.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.31.0...runner-executor-v0.32.0) (2026-12-13)


### Features

* send voice messages directly to gpt-6.3 astra in codex ([#55832](https://github.com/okou-ai/okou/issues/55832)) ([6e98602](https://github.com/okou-ai/okou/commit/6e98602e930eb9fa51ce8f0491afc8b3038fcc1a))

## [0.31.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.18...runner-executor-v0.31.0) (2026-12-12)


### Features

* show live and recent run diagnostics in chat ([#55928](https://github.com/okou-ai/okou/issues/55928)) ([0234dbf](https://github.com/okou-ai/okou/commit/0234dbf7714ba3df86578f622a44272082f96478))

## [0.30.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.17...runner-executor-v0.30.18) (2026-12-12)


### Bug Fixes

* **runner:** keep signed agent tokens outside the sandbox ([#55836](https://github.com/okou-ai/okou/issues/55836)) ([e876a36](https://github.com/okou-ai/okou/commit/e876a36ee7f68b4130f1ee1bc7d9b1c7a105ca7c))

## [0.30.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.16...runner-executor-v0.30.17) (2026-12-11)

## [0.30.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.15...runner-executor-v0.30.16) (2026-12-11)

## [0.30.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.14...runner-executor-v0.30.15) (2026-12-11)

## [0.30.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.13...runner-executor-v0.30.14) (2026-12-11)

## [0.30.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.12...runner-executor-v0.30.13) (2026-12-11)


### Performance Improvements

* **runner:** pipeline large ordered storage pairs ([#55629](https://github.com/okou-ai/okou/issues/55629)) ([1ffe687](https://github.com/okou-ai/okou/commit/1ffe687ad6589191a20ecd1a02330b59e77badbb))

## [0.30.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.11...runner-executor-v0.30.12) (2026-12-11)

## [0.30.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.10...runner-executor-v0.30.11) (2026-12-11)

## [0.30.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.9...runner-executor-v0.30.10) (2026-12-10)

## [0.30.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.8...runner-executor-v0.30.9) (2026-12-10)


### Performance Improvements

* **runner:** pipeline prepared-storage initial and decoded_tail batches ([#55430](https://github.com/okou-ai/okou/issues/55430)) ([516e6f8](https://github.com/okou-ai/okou/commit/516e6f8e4b5f3a9bc1c9d6edfee246b99e9587a6))

## [0.30.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.7...runner-executor-v0.30.8) (2026-12-10)

## [0.30.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.6...runner-executor-v0.30.7) (2026-12-10)

## [0.30.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.5...runner-executor-v0.30.6) (2026-12-10)

## [0.30.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.4...runner-executor-v0.30.5) (2026-12-10)


### Performance Improvements

* **runner:** pipeline multi-batch guest storage apply with bounded 1-deep 0x2a framing ([#55351](https://github.com/okou-ai/okou/issues/55351)) ([0644c18](https://github.com/okou-ai/okou/commit/0644c187b56731ed4aed6fb8f5004b586ed27e37))

## [0.30.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.3...runner-executor-v0.30.4) (2026-12-09)


### Performance Improvements

* **runner:** eliminate host payload copies in guest storage apply via vectored framing ([#55338](https://github.com/okou-ai/okou/issues/55338)) ([525132c](https://github.com/okou-ai/okou/commit/525132c86d3d60615af68fea8dab2ffe53780e20))

## [0.30.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.2...runner-executor-v0.30.3) (2026-12-09)

## [0.30.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.1...runner-executor-v0.30.2) (2026-12-09)


### Performance Improvements

* **runner:** avoid ordinary-read starvation under small fresh delivery ([#55302](https://github.com/okou-ai/okou/issues/55302)) ([5ae870b](https://github.com/okou-ai/okou/commit/5ae870b39875aee018120c522558c5576b5c0707))

## [0.30.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.30.0...runner-executor-v0.30.1) (2026-12-09)

## [0.30.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.17...runner-executor-v0.30.0) (2026-12-09)


### Features

* **runner:** report subscription llm usage to axiom ([#55166](https://github.com/okou-ai/okou/issues/55166)) ([f255e7f](https://github.com/okou-ai/okou/commit/f255e7fef886bd93a79d805087e1c534f3f87bb5))

## [0.29.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.16...runner-executor-v0.29.17) (2026-12-08)

## [0.29.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.15...runner-executor-v0.29.16) (2026-12-08)

## [0.29.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.14...runner-executor-v0.29.15) (2026-12-08)

## [0.29.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.13...runner-executor-v0.29.14) (2026-12-08)


### Refactoring

* **runner-executor:** own storage batch buffers during apply ([#54999](https://github.com/okou-ai/okou/issues/54999)) ([e53ee88](https://github.com/okou-ai/okou/commit/e53ee88821587a5e71c9a3ceb33ef3f08bbab7b1)) [#54990](https://github.com/okou-ai/okou/issues/54990)

## [0.29.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.12...runner-executor-v0.29.13) (2026-12-08)

## [0.29.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.11...runner-executor-v0.29.12) (2026-12-08)


### Refactoring

* **runner:** clarify rootfs directory descriptor ownership ([#54972](https://github.com/okou-ai/okou/issues/54972)) ([d3193f0](https://github.com/okou-ai/okou/commit/d3193f05c21bc4b13fc27016d3f1fc6955e7129b))

## [0.29.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.10...runner-executor-v0.29.11) (2026-12-07)

## [0.29.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.9...runner-executor-v0.29.10) (2026-12-07)

## [0.29.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.8...runner-executor-v0.29.9) (2026-12-07)

## [0.29.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.7...runner-executor-v0.29.8) (2026-12-07)

## [0.29.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.6...runner-executor-v0.29.7) (2026-12-07)

## [0.29.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.5...runner-executor-v0.29.6) (2026-12-07)

## [0.29.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.4...runner-executor-v0.29.5) (2026-12-07)


### Refactoring

* **guest-agent:** remove output secret masking ([#54764](https://github.com/okou-ai/okou/issues/54764)) ([7eccc37](https://github.com/okou-ai/okou/commit/7eccc37b728d027930aec326f0dd4559576ad772))

## [0.29.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.3...runner-executor-v0.29.4) (2026-12-07)


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))

## [0.29.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.2...runner-executor-v0.29.3) (2026-12-07)

## [0.29.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.1...runner-executor-v0.29.2) (2026-12-06)


### Refactoring

* **runner-network:** share bounded axiom diagnostic ingestion ([#54659](https://github.com/okou-ai/okou/issues/54659)) ([1a35d76](https://github.com/okou-ai/okou/commit/1a35d76bd503bdd418c60a2cc7788cd8d65d1154)) [#54654](https://github.com/okou-ai/okou/issues/54654)


### Performance Improvements

* **runner:** inline bounded fresh storage archives across eligible starts ([#54642](https://github.com/okou-ai/okou/issues/54642)) ([5d6667e](https://github.com/okou-ai/okou/commit/5d6667e0322fd262a5fe4893046be287fc053a38))

## [0.29.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.29.0...runner-executor-v0.29.1) (2026-12-06)

## [0.29.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.27...runner-executor-v0.29.0) (2026-12-06)


### Features

* report actual runner storage mounts in activity debug ([#54587](https://github.com/okou-ai/okou/issues/54587)) ([5298676](https://github.com/okou-ai/okou/commit/5298676a8619c4d502dc8af50aba2bb3ac65704b))

## [0.28.27](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.26...runner-executor-v0.28.27) (2026-12-06)


### Bug Fixes

* **antigravity:** surface reconnect_required and post-reconnect recovery ([#54469](https://github.com/okou-ai/okou/issues/54469)) ([8e5c328](https://github.com/okou-ai/okou/commit/8e5c328177abdbed107ec7b8bde163cba3038cb0))


### Performance Improvements

* **runner:** inline warm storage archives across home, sandbox, and multi-batch starts ([#54430](https://github.com/okou-ai/okou/issues/54430)) ([0f35bc4](https://github.com/okou-ai/okou/commit/0f35bc4932c3230ced2e39e95b22445e8a16bb93))

## [0.28.26](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.25...runner-executor-v0.28.26) (2026-12-05)

## [0.28.25](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.24...runner-executor-v0.28.25) (2026-12-05)

## [0.28.24](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.23...runner-executor-v0.28.24) (2026-12-05)

## [0.28.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.22...runner-executor-v0.28.23) (2026-12-04)


### Refactoring

* **runner-executor:** share guest runtime preparation outcomes ([#54329](https://github.com/okou-ai/okou/issues/54329)) ([d34ed4d](https://github.com/okou-ai/okou/commit/d34ed4d0b154ca9d702a9364bbce619eba1ba461))

## [0.28.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.21...runner-executor-v0.28.22) (2026-12-04)

## [0.28.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.20...runner-executor-v0.28.21) (2026-12-04)


### Performance Improvements

* **runner:** avoid staging archives in a single mixed storage apply ([#53404](https://github.com/okou-ai/okou/issues/53404)) ([db9eb7c](https://github.com/okou-ai/okou/commit/db9eb7c45276aa6a98d777d8fc2bbb95bbc1f18a))

## [0.28.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.19...runner-executor-v0.28.20) (2026-12-04)

## [0.28.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.18...runner-executor-v0.28.19) (2026-12-03)

## [0.28.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.17...runner-executor-v0.28.18) (2026-12-03)

## [0.28.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.16...runner-executor-v0.28.17) (2026-12-03)

## [0.28.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.15...runner-executor-v0.28.16) (2026-12-03)

## [0.28.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.14...runner-executor-v0.28.15) (2026-12-03)

## [0.28.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.13...runner-executor-v0.28.14) (2026-12-03)

## [0.28.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.12...runner-executor-v0.28.13) (2026-12-03)

## [0.28.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.11...runner-executor-v0.28.12) (2026-12-03)


### Refactoring

* **runner:** require the run debug flag ([#53110](https://github.com/okou-ai/okou/issues/53110)) ([83be711](https://github.com/okou-ai/okou/commit/83be7110f987d34967677c3afefb0a1d3c6e0048))


### Performance Improvements

* **runner:** inline isolated artifact replacements on reused home ([#53100](https://github.com/okou-ai/okou/issues/53100)) ([3713611](https://github.com/okou-ai/okou/commit/3713611d3d0a56f7928c1e9858bd9ee514d09648))

## [0.28.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.10...runner-executor-v0.28.11) (2026-12-03)

## [0.28.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.9...runner-executor-v0.28.10) (2026-12-02)


### Refactoring

* **guest-agent:** retire the standalone session history verifier ([#53025](https://github.com/okou-ai/okou/issues/53025)) ([9826210](https://github.com/okou-ai/okou/commit/98262108953f185b22e48c56df1302c0b91ac286))

## [0.28.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.8...runner-executor-v0.28.9) (2026-12-02)

## [0.28.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.7...runner-executor-v0.28.8) (2026-12-02)

## [0.28.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.6...runner-executor-v0.28.7) (2026-12-02)

## [0.28.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.5...runner-executor-v0.28.6) (2026-12-02)

## [0.28.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.4...runner-executor-v0.28.5) (2026-12-02)


### Performance Improvements

* **storage:** apply ready batches in one guest call ([#52861](https://github.com/okou-ai/okou/issues/52861)) ([dee7d29](https://github.com/okou-ai/okou/commit/dee7d2932971c355ad59354e21d83f15ff60a197))

## [0.28.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.3...runner-executor-v0.28.4) (2026-12-02)

## [0.28.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.2...runner-executor-v0.28.3) (2026-12-02)

## [0.28.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.1...runner-executor-v0.28.2) (2026-12-02)

## [0.28.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.28.0...runner-executor-v0.28.1) (2026-12-01)

## [0.28.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.25...runner-executor-v0.28.0) (2026-12-01)


### Features

* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))

## [0.27.25](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.24...runner-executor-v0.27.25) (2026-12-01)

## [0.27.24](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.23...runner-executor-v0.27.24) (2026-12-01)


### Performance Improvements

* **runner:** overlap exact sandbox restore with storage selection ([#52341](https://github.com/okou-ai/okou/issues/52341)) ([39dc1dd](https://github.com/okou-ai/okou/commit/39dc1ddc60f4bf87d505e8f3d74cf1e06baa839d))

## [0.27.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.22...runner-executor-v0.27.23) (2026-12-01)


### Refactoring

* **storage:** remove legacy home instruction cleanup ([#52322](https://github.com/okou-ai/okou/issues/52322)) ([5080f8f](https://github.com/okou-ai/okou/commit/5080f8f56817954b81d3bad3a5615c3dae186b88))

## [0.27.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.21...runner-executor-v0.27.22) (2026-12-01)


### Refactoring

* **storage:** remove duplicate fresh delivery telemetry ([#52301](https://github.com/okou-ai/okou/issues/52301)) ([a59f781](https://github.com/okou-ai/okou/commit/a59f781a2ab881a838a77be3d7dd85de27ff2d0f))


### Performance Improvements

* **runner:** fold exact sandbox instructions check into guest restore ([#52309](https://github.com/okou-ai/okou/issues/52309)) ([db6f9fd](https://github.com/okou-ai/okou/commit/db6f9fd4da2aa1e37326474eaaa25436ddd14dc0))

## [0.27.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.20...runner-executor-v0.27.21) (2026-12-01)


### Refactoring

* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))


### Performance Improvements

* **runner:** fold fresh home instructions check into pending restore ([#52255](https://github.com/okou-ai/okou/issues/52255)) ([ffb8eb9](https://github.com/okou-ai/okou/commit/ffb8eb911b504720ca73d5d111e4c194ee26b6c2))
* **runner:** overlap fresh instructions apply with bootstrap publication ([#52285](https://github.com/okou-ai/okou/issues/52285)) ([85a0c1e](https://github.com/okou-ai/okou/commit/85a0c1e2a9b88ddf7d35105d3f70dbb064a084f6))

## [0.27.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.19...runner-executor-v0.27.20) (2026-12-01)


### Performance Improvements

* **runner:** skip redundant apply for reused empty memory ([#52230](https://github.com/okou-ai/okou/issues/52230)) ([acfe576](https://github.com/okou-ai/okou/commit/acfe576c932ab382bae23110ca318daa5cb52d07))

## [0.27.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.18...runner-executor-v0.27.19) (2026-12-01)


### Refactoring

* **guest-control:** unify process-control outcome adaptation ([#52207](https://github.com/okou-ai/okou/issues/52207)) ([90488c8](https://github.com/okou-ai/okou/commit/90488c8d026585ea489e337e62358a246e315490))


### Performance Improvements

* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))

## [0.27.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.17...runner-executor-v0.27.18) (2026-12-01)

## [0.27.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.16...runner-executor-v0.27.17) (2026-11-30)

## [0.27.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.15...runner-executor-v0.27.16) (2026-11-30)


### Performance Improvements

* **runner:** overlap blank activation with storage selection ([#52116](https://github.com/okou-ai/okou/issues/52116)) ([e51c0dd](https://github.com/okou-ai/okou/commit/e51c0dd8029431999f70f78562d71da432416ff8))

## [0.27.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.14...runner-executor-v0.27.15) (2026-11-30)

## [0.27.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.13...runner-executor-v0.27.14) (2026-11-30)


### Performance Improvements

* **runner:** overlap cold guest start with storage selection ([#52088](https://github.com/okou-ai/okou/issues/52088)) ([da6cd91](https://github.com/okou-ai/okou/commit/da6cd91197f6e17abf03e41ea429ade53b986c44))

## [0.27.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.12...runner-executor-v0.27.13) (2026-11-30)

## [0.27.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.11...runner-executor-v0.27.12) (2026-11-30)


### Performance Improvements

* **runner:** overlap cold sandbox creation with storage preparation ([#52032](https://github.com/okou-ai/okou/issues/52032)) ([9895c9d](https://github.com/okou-ai/okou/commit/9895c9d201084292f261696b2b504ef69b4ac576))

## [0.27.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.10...runner-executor-v0.27.11) (2026-11-30)


### Performance Improvements

* **runner:** inline warm archives on cold startup ([#52008](https://github.com/okou-ai/okou/issues/52008)) ([9c515c6](https://github.com/okou-ai/okou/commit/9c515c6bb8203339bee53f04903e3851dd12a943))

## [0.27.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.9...runner-executor-v0.27.10) (2026-11-30)

## [0.27.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.8...runner-executor-v0.27.9) (2026-11-30)

## [0.27.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.7...runner-executor-v0.27.8) (2026-11-30)

## [0.27.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.6...runner-executor-v0.27.7) (2026-11-30)

## [0.27.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.5...runner-executor-v0.27.6) (2026-11-29)


### Refactoring

* remove remaining ANTHROPIC_API_KEY and ANTHROPIC_AUTH_TOKEN references ([#51899](https://github.com/okou-ai/okou/issues/51899)) ([cb2ea51](https://github.com/okou-ai/okou/commit/cb2ea515562ae243d59b5385504a536cec7ed70d))

## [0.27.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.4...runner-executor-v0.27.5) (2026-11-29)

## [0.27.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.3...runner-executor-v0.27.4) (2026-11-29)

## [0.27.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.2...runner-executor-v0.27.3) (2026-11-28)


### Performance Improvements

* **runner:** fold home instructions check into guest restore ([#51724](https://github.com/okou-ai/okou/issues/51724)) ([78de785](https://github.com/okou-ai/okou/commit/78de785bbbbf9acb8768a1d5d275a5f1bfd304f2))

## [0.27.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.1...runner-executor-v0.27.2) (2026-11-28)

## [0.27.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.27.0...runner-executor-v0.27.1) (2026-11-28)

## [0.27.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.26.0...runner-executor-v0.27.0) (2026-11-28)


### Features

* complete credential placeholders in runner firewalls ([#51596](https://github.com/okou-ai/okou/issues/51596)) ([8daaa6e](https://github.com/okou-ai/okou/commit/8daaa6e60c0bec5ebeb47fa5da709339c3ff2a2c))

## [0.26.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.25.3...runner-executor-v0.26.0) (2026-11-28)


### Features

* **antigravity:** enable native acp session resume and native audio voice prompts ([#51626](https://github.com/okou-ai/okou/issues/51626)) ([2d8e12a](https://github.com/okou-ai/okou/commit/2d8e12a11218b0de9be7f18d2b8ed97aa5fcb483))

## [0.25.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.25.2...runner-executor-v0.25.3) (2026-11-27)


### Refactoring

* **runner:** retire preserved download checks for instructions ([#51570](https://github.com/okou-ai/okou/issues/51570)) ([8e032d2](https://github.com/okou-ai/okou/commit/8e032d2f6c483b9e12eab92fa68004b42af9f9e3))


### Performance Improvements

* **runner-storage:** inline warm archives during mixed storage apply ([#51600](https://github.com/okou-ai/okou/issues/51600)) ([bdb05ea](https://github.com/okou-ai/okou/commit/bdb05eaedd853330ed18649d06ea545e53700cba))

## [0.25.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.25.1...runner-executor-v0.25.2) (2026-11-27)


### Refactoring

* remove legacy model-provider firewall placeholders ([#51539](https://github.com/okou-ai/okou/issues/51539)) ([b7866b2](https://github.com/okou-ai/okou/commit/b7866b2a60d33a6a8d48ad2be6aa0d2764889539))

## [0.25.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.25.0...runner-executor-v0.25.1) (2026-11-27)


### Refactoring

* activate namespaced model-provider placeholders ([#51511](https://github.com/okou-ai/okou/issues/51511)) ([2d9c601](https://github.com/okou-ai/okou/commit/2d9c60194fba31e02e76be1be085822bb9932648))


### Performance Improvements

* **runner:** reuse memory during the instructions check ([#51513](https://github.com/okou-ai/okou/issues/51513)) ([63edb54](https://github.com/okou-ai/okou/commit/63edb54e292ddc275688ac78ee7fb5158e563fa1))

## [0.25.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.19...runner-executor-v0.25.0) (2026-11-27)


### Features

* prepare runner for namespaced model-provider placeholders ([#51465](https://github.com/okou-ai/okou/issues/51465)) ([4a5ade7](https://github.com/okou-ai/okou/commit/4a5ade759f6e280c61cc2b14fa39857a63ceafbb))

## [0.24.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.18...runner-executor-v0.24.19) (2026-11-27)


### Performance Improvements

* **runner:** skip duplicate home mount on fresh startup ([#51452](https://github.com/okou-ai/okou/issues/51452)) ([1cb591e](https://github.com/okou-ai/okou/commit/1cb591e43d54c3fe8f1158b8731a170bff79ab51))

## [0.24.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.17...runner-executor-v0.24.18) (2026-11-27)


### Performance Improvements

* **runner-storage:** inline small fresh artifacts on blank startup ([#51388](https://github.com/okou-ai/okou/issues/51388)) ([14bb67e](https://github.com/okou-ai/okou/commit/14bb67e2e1267daf8ec0cd511adfb77c8415970c))

## [0.24.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.16...runner-executor-v0.24.17) (2026-11-27)

## [0.24.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.15...runner-executor-v0.24.16) (2026-11-27)

## [0.24.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.14...runner-executor-v0.24.15) (2026-11-27)


### Bug Fixes

* **runner:** continue on reused home storage path conflicts ([#51209](https://github.com/okou-ai/okou/issues/51209)) ([3b5b850](https://github.com/okou-ai/okou/commit/3b5b850feefe88f6001e7ea90a8dcf48e20d568e))

## [0.24.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.13...runner-executor-v0.24.14) (2026-11-27)

## [0.24.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.12...runner-executor-v0.24.13) (2026-11-26)


### Refactoring

* **runner:** retire legacy startup dispatch fields ([#51189](https://github.com/okou-ai/okou/issues/51189)) ([ae83fa7](https://github.com/okou-ai/okou/commit/ae83fa732618ccd8d0fa0d1bd3172c7c4c7ecd41))


### Performance Improvements

* **runner:** inline warm artifact archives on blank startup ([#51172](https://github.com/okou-ai/okou/issues/51172)) ([65d01d2](https://github.com/okou-ai/okou/commit/65d01d216eeba83e5ea7687eb60c9ec5681f8ef5))

## [0.24.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.11...runner-executor-v0.24.12) (2026-11-26)

## [0.24.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.10...runner-executor-v0.24.11) (2026-11-26)

## [0.24.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.9...runner-executor-v0.24.10) (2026-11-26)

## [0.24.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.8...runner-executor-v0.24.9) (2026-11-26)

## [0.24.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.7...runner-executor-v0.24.8) (2026-11-26)


### Bug Fixes

* **runner:** finish antigravity runs and forward their disallowed tools ([#50962](https://github.com/okou-ai/okou/issues/50962)) ([ab3428a](https://github.com/okou-ai/okou/commit/ab3428a58305077c974be77fa604f962424d66b4))

## [0.24.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.6...runner-executor-v0.24.7) (2026-11-25)

## [0.24.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.5...runner-executor-v0.24.6) (2026-11-25)

## [0.24.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.4...runner-executor-v0.24.5) (2026-11-24)

## [0.24.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.3...runner-executor-v0.24.4) (2026-11-24)

## [0.24.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.2...runner-executor-v0.24.3) (2026-11-24)


### Performance Improvements

* **runner:** compact decoded storage apply manifests ([#50508](https://github.com/okou-ai/okou/issues/50508)) ([65487f7](https://github.com/okou-ai/okou/commit/65487f765b77fdb941a715f238660dc3add05f81))

## [0.24.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.1...runner-executor-v0.24.2) (2026-11-24)

## [0.24.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.24.0...runner-executor-v0.24.1) (2026-11-24)

## [0.24.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.28...runner-executor-v0.24.0) (2026-11-24)


### Features

* **runner:** execute gemini 4 turns with antigravity cli ([#50389](https://github.com/okou-ai/okou/issues/50389)) ([17f9b83](https://github.com/okou-ai/okou/commit/17f9b831b49c876e71002ac641b338badf0bff40))

## [0.23.28](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.27...runner-executor-v0.23.28) (2026-11-24)

## [0.23.27](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.26...runner-executor-v0.23.27) (2026-11-24)

## [0.23.26](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.25...runner-executor-v0.23.26) (2026-11-24)

## [0.23.25](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.24...runner-executor-v0.23.25) (2026-11-23)

## [0.23.24](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.23...runner-executor-v0.23.24) (2026-11-23)

## [0.23.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.22...runner-executor-v0.23.23) (2026-11-23)

## [0.23.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.21...runner-executor-v0.23.22) (2026-11-23)

## [0.23.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.20...runner-executor-v0.23.21) (2026-11-23)

## [0.23.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.19...runner-executor-v0.23.20) (2026-11-23)

## [0.23.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.18...runner-executor-v0.23.19) (2026-11-23)


### Performance Improvements

* **runner:** prewarm committed memory archives ([#50072](https://github.com/okou-ai/okou/issues/50072)) ([9c7ce5a](https://github.com/okou-ai/okou/commit/9c7ce5ab35704edc606231b1976ab826fa8e4df3))

## [0.23.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.17...runner-executor-v0.23.18) (2026-11-23)

## [0.23.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.16...runner-executor-v0.23.17) (2026-11-22)


### Refactoring

* migrate run telemetry and runner callbacks ([#50027](https://github.com/okou-ai/okou/issues/50027)) ([08dc352](https://github.com/okou-ai/okou/commit/08dc352da3fda206528eaddfef6bb60efcf68db6))

## [0.23.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.15...runner-executor-v0.23.16) (2026-11-22)

## [0.23.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.14...runner-executor-v0.23.15) (2026-11-22)

## [0.23.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.13...runner-executor-v0.23.14) (2026-11-22)


### Refactoring

* **runner-executor:** share sequential guest storage application ([#49891](https://github.com/okou-ai/okou/issues/49891)) ([44d1a47](https://github.com/okou-ai/okou/commit/44d1a4798ac74df4e8ede19b22fa7875fc8b2db3))

## [0.23.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.12...runner-executor-v0.23.13) (2026-11-21)

## [0.23.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.11...runner-executor-v0.23.12) (2026-11-21)

## [0.23.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.10...runner-executor-v0.23.11) (2026-11-21)

## [0.23.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.9...runner-executor-v0.23.10) (2026-11-21)

## [0.23.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.8...runner-executor-v0.23.9) (2026-11-21)

## [0.23.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.7...runner-executor-v0.23.8) (2026-11-21)

## [0.23.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.6...runner-executor-v0.23.7) (2026-11-20)


### Refactoring

* **runner:** retire optional execution package handling ([#49568](https://github.com/okou-ai/okou/issues/49568)) ([3ec3a12](https://github.com/okou-ai/okou/commit/3ec3a12f234394a2594d07852747fe45f1c08433))

## [0.23.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.5...runner-executor-v0.23.6) (2026-11-20)


### Bug Fixes

* **runner:** isolate optional package mount failures ([#49375](https://github.com/okou-ai/okou/issues/49375)) ([56468e0](https://github.com/okou-ai/okou/commit/56468e04dfb10c1adce08e41698106db41ec6bf3))

## [0.23.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.4...runner-executor-v0.23.5) (2026-11-20)

## [0.23.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.3...runner-executor-v0.23.4) (2026-11-20)

## [0.23.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.2...runner-executor-v0.23.3) (2026-11-20)

## [0.23.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.1...runner-executor-v0.23.2) (2026-11-20)

## [0.23.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.23.0...runner-executor-v0.23.1) (2026-11-20)

## [0.23.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.13...runner-executor-v0.23.0) (2026-11-20)


### Features

* **runner:** accept optionality on execution Skill bundles ([#49266](https://github.com/okou-ai/okou/issues/49266)) ([64bd508](https://github.com/okou-ai/okou/commit/64bd508da7156eac1672d135fdca8fe9437501ec))

## [0.22.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.12...runner-executor-v0.22.13) (2026-11-20)

## [0.22.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.11...runner-executor-v0.22.12) (2026-11-19)

## [0.22.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.10...runner-executor-v0.22.11) (2026-11-19)


### Refactoring

* **runner:** unify home image preparation ([#49131](https://github.com/okou-ai/okou/issues/49131)) ([e831cb1](https://github.com/okou-ai/okou/commit/e831cb18e971db5b85ed819460d282d632c62c21))

## [0.22.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.9...runner-executor-v0.22.10) (2026-11-19)

## [0.22.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.8...runner-executor-v0.22.9) (2026-11-19)

## [0.22.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.7...runner-executor-v0.22.8) (2026-11-19)

## [0.22.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.6...runner-executor-v0.22.7) (2026-11-19)

## [0.22.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.5...runner-executor-v0.22.6) (2026-11-19)

## [0.22.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.4...runner-executor-v0.22.5) (2026-11-19)

## [0.22.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.3...runner-executor-v0.22.4) (2026-11-18)

## [0.22.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.2...runner-executor-v0.22.3) (2026-11-18)


### Refactoring

* **firewall:** retire legacy resolver and envelope compatibility ([#48739](https://github.com/okou-ai/okou/issues/48739)) ([7dcd7ca](https://github.com/okou-ai/okou/commit/7dcd7cac45f2b26e253703533fc7f1097609c0f6))

## [0.22.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.1...runner-executor-v0.22.2) (2026-11-18)


### Performance Improvements

* **api:** remove execution-startup secret encryption ([#48677](https://github.com/okou-ai/okou/issues/48677)) ([ffad11e](https://github.com/okou-ai/okou/commit/ffad11eaaca4de2da2218225794d16f39c2b7796))

## [0.22.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.22.0...runner-executor-v0.22.1) (2026-11-18)

## [0.22.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.55...runner-executor-v0.22.0) (2026-11-18)


### Features

* **runner:** attribute home lifecycle and entry-lock latency ([#48623](https://github.com/okou-ai/okou/issues/48623)) ([4ddc9c7](https://github.com/okou-ai/okou/commit/4ddc9c76a7d6d9e4d0b0055d5c84cfe6c562f593))

## [0.21.55](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.54...runner-executor-v0.21.55) (2026-11-18)


### Refactoring

* **firewall:** separate host resolver authority from guest identity ([#48459](https://github.com/okou-ai/okou/issues/48459)) ([949de84](https://github.com/okou-ai/okou/commit/949de843f47dd8152058c7d7e2ca8a418305f0fc))

## [0.21.54](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.53...runner-executor-v0.21.54) (2026-11-18)


### Bug Fixes

* classify codex terminal failures and agent oom ([#48521](https://github.com/okou-ai/okou/issues/48521)) ([00075f2](https://github.com/okou-ai/okou/commit/00075f2f8a0d64e6aa8c3cecc8dc7bdc6cccde5f))
* **runner:** bound guest disk recovery by time and capacity ([#48523](https://github.com/okou-ai/okou/issues/48523)) ([6107729](https://github.com/okou-ai/okou/commit/61077298e7c6594e68b818d99c5ec5eeab68ae6b))

## [0.21.53](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.52...runner-executor-v0.21.53) (2026-11-18)

## [0.21.52](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.51...runner-executor-v0.21.52) (2026-11-18)


### Performance Improvements

* **runner:** borrow decoded file contents during guest apply ([#48426](https://github.com/okou-ai/okou/issues/48426)) ([cb7d9e7](https://github.com/okou-ai/okou/commit/cb7d9e73ee9bf10be6ce4466526c8c39414011cb))

## [0.21.51](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.50...runner-executor-v0.21.51) (2026-11-18)

## [0.21.50](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.49...runner-executor-v0.21.50) (2026-11-17)

## [0.21.49](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.48...runner-executor-v0.21.49) (2026-11-17)


### Performance Improvements

* **runner:** attribute archive staging writes ([#48338](https://github.com/okou-ai/okou/issues/48338)) ([1aeffbc](https://github.com/okou-ai/okou/commit/1aeffbc8c757415acb407157dba177305ed1b210))

## [0.21.48](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.47...runner-executor-v0.21.48) (2026-11-17)

## [0.21.47](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.46...runner-executor-v0.21.47) (2026-11-17)

## [0.21.46](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.45...runner-executor-v0.21.46) (2026-11-17)


### Refactoring

* **runner:** remove unused execution overrides ([#48162](https://github.com/okou-ai/okou/issues/48162)) ([1f0afc6](https://github.com/okou-ai/okou/commit/1f0afc6aa21f773b54c1d64b540280698e58f699))

## [0.21.45](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.44...runner-executor-v0.21.45) (2026-11-17)

## [0.21.44](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.43...runner-executor-v0.21.44) (2026-11-17)

## [0.21.43](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.42...runner-executor-v0.21.43) (2026-11-17)

## [0.21.42](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.41...runner-executor-v0.21.42) (2026-11-16)

## [0.21.41](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.40...runner-executor-v0.21.41) (2026-11-16)

## [0.21.40](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.39...runner-executor-v0.21.40) (2026-11-16)


### Refactoring

* **runtime:** share sorted environment entry validation ([#47883](https://github.com/okou-ai/okou/issues/47883)) ([2170f64](https://github.com/okou-ai/okou/commit/2170f647745a06ae5957e4e230ff3701a9b14e1f))

## [0.21.39](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.38...runner-executor-v0.21.39) (2026-11-16)

## [0.21.38](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.37...runner-executor-v0.21.38) (2026-11-16)

## [0.21.37](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.36...runner-executor-v0.21.37) (2026-11-16)

## [0.21.36](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.35...runner-executor-v0.21.36) (2026-11-16)

## [0.21.35](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.34...runner-executor-v0.21.35) (2026-11-16)

## [0.21.34](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.33...runner-executor-v0.21.34) (2026-11-15)


### Refactoring

* **runner:** finish native execution model cleanup ([#47328](https://github.com/okou-ai/okou/issues/47328)) ([d4f131f](https://github.com/okou-ai/okou/commit/d4f131fab3253a843b49afaf4589afa043c8ce13))
* **runner:** model direct execution without claim scaffolding ([#47235](https://github.com/okou-ai/okou/issues/47235)) ([8bf20fb](https://github.com/okou-ai/okou/commit/8bf20fb75b2788038d699332435a84e551660c49))

## [0.21.33](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.32...runner-executor-v0.21.33) (2026-11-14)

## [0.21.32](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.31...runner-executor-v0.21.32) (2026-11-14)

## [0.21.31](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.30...runner-executor-v0.21.31) (2026-11-14)

## [0.21.30](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.29...runner-executor-v0.21.30) (2026-11-14)

## [0.21.29](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.28...runner-executor-v0.21.29) (2026-11-14)


### Refactoring

* **runner:** retire legacy run acquisition clients ([#47100](https://github.com/okou-ai/okou/issues/47100)) ([a9904bc](https://github.com/okou-ai/okou/commit/a9904bc0c2405516d10168768e09a410f10541eb))

## [0.21.28](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.27...runner-executor-v0.21.28) (2026-11-13)

## [0.21.27](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.26...runner-executor-v0.21.27) (2026-11-13)

## [0.21.26](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.25...runner-executor-v0.21.26) (2026-11-13)

## [0.21.25](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.24...runner-executor-v0.21.25) (2026-11-13)

## [0.21.24](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.23...runner-executor-v0.21.24) (2026-11-13)

## [0.21.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.22...runner-executor-v0.21.23) (2026-11-13)

## [0.21.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.21...runner-executor-v0.21.22) (2026-11-12)

## [0.21.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.20...runner-executor-v0.21.21) (2026-11-12)

## [0.21.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.19...runner-executor-v0.21.20) (2026-11-12)

## [0.21.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.18...runner-executor-v0.21.19) (2026-11-12)

## [0.21.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.17...runner-executor-v0.21.18) (2026-11-12)


### Refactoring

* **runner:** reuse existing domain error conversion paths ([#46663](https://github.com/okou-ai/okou/issues/46663)) ([e520c67](https://github.com/okou-ai/okou/commit/e520c67b283822d3a9b36db29bc3fdef86849619))

## [0.21.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.16...runner-executor-v0.21.17) (2026-11-11)

## [0.21.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.15...runner-executor-v0.21.16) (2026-11-11)

## [0.21.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.14...runner-executor-v0.21.15) (2026-11-11)

## [0.21.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.13...runner-executor-v0.21.14) (2026-11-11)

## [0.21.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.12...runner-executor-v0.21.13) (2026-11-11)

## [0.21.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.11...runner-executor-v0.21.12) (2026-11-11)

## [0.21.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.10...runner-executor-v0.21.11) (2026-11-11)

## [0.21.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.9...runner-executor-v0.21.10) (2026-11-10)


### Performance Improvements

* **runner:** negotiate gzip for api json responses ([#46459](https://github.com/okou-ai/okou/issues/46459)) ([c02d10c](https://github.com/okou-ai/okou/commit/c02d10cd31ce971e6e6b50f6fab80aa03af140a9))

## [0.21.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.8...runner-executor-v0.21.9) (2026-11-10)


### Performance Improvements

* **runner:** overlap split storage application with source preparation ([#46416](https://github.com/okou-ai/okou/issues/46416)) ([753d1b5](https://github.com/okou-ai/okou/commit/753d1b55b6b937b554f20673bc4bb97fd09541b9))

## [0.21.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.7...runner-executor-v0.21.8) (2026-11-10)

## [0.21.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.6...runner-executor-v0.21.7) (2026-11-10)

## [0.21.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.5...runner-executor-v0.21.6) (2026-11-10)

## [0.21.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.4...runner-executor-v0.21.5) (2026-11-10)

## [0.21.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.3...runner-executor-v0.21.4) (2026-11-09)

## [0.21.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.2...runner-executor-v0.21.3) (2026-11-09)

## [0.21.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.1...runner-executor-v0.21.2) (2026-11-09)

## [0.21.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.21.0...runner-executor-v0.21.1) (2026-11-09)


### Performance Improvements

* **runner:** combine prewarmed blanks with cached homes ([#45982](https://github.com/okou-ai/okou/issues/45982)) ([1f635c4](https://github.com/okou-ai/okou/commit/1f635c4ff9baa72a4203a727dde742058d8def9f))

## [0.21.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.20.3...runner-executor-v0.21.0) (2026-11-08)


### Features

* prepare template guidance bundle readers ([#45935](https://github.com/okou-ai/okou/issues/45935)) ([f7dce82](https://github.com/okou-ai/okou/commit/f7dce82c3f8feef4c1b1269552c69b839cfcf9c6))

## [0.20.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.20.2...runner-executor-v0.20.3) (2026-11-07)


### Performance Improvements

* **runner:** overlap ready storage with cold archive delivery ([#45841](https://github.com/okou-ai/okou/issues/45841)) ([109d67a](https://github.com/okou-ai/okou/commit/109d67a03b63a3e53938af322ae13a7dd6507a52))

## [0.20.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.20.1...runner-executor-v0.20.2) (2026-11-07)

## [0.20.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.20.0...runner-executor-v0.20.1) (2026-11-07)


### Refactoring

* **runner-host:** share json file-access test observation ([#45824](https://github.com/okou-ai/okou/issues/45824)) ([7e4918a](https://github.com/okou-ai/okou/commit/7e4918a6ae6e250dca3732384b3f7a9ce5c281d6))

## [0.20.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.26...runner-executor-v0.20.0) (2026-11-07)


### Features

* **guest-storage:** add event-driven pending archive readiness ([#45766](https://github.com/okou-ai/okou/issues/45766)) ([2fe135a](https://github.com/okou-ai/okou/commit/2fe135ae51a7a4a3624917b3a987b43ab142b9b5))

## [0.19.26](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.25...runner-executor-v0.19.26) (2026-11-06)

## [0.19.25](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.24...runner-executor-v0.19.25) (2026-11-06)

## [0.19.24](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.23...runner-executor-v0.19.24) (2026-11-06)

## [0.19.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.22...runner-executor-v0.19.23) (2026-11-06)

## [0.19.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.21...runner-executor-v0.19.22) (2026-11-06)


### Performance Improvements

* **runner:** attribute proxy registration stages ([#45643](https://github.com/okou-ai/okou/issues/45643)) ([955305f](https://github.com/okou-ai/okou/commit/955305f6facb4ad91e711141847bef87b63e2660))

## [0.19.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.20...runner-executor-v0.19.21) (2026-11-06)


### Bug Fixes

* **runner:** centralize api reset recovery ([#45632](https://github.com/okou-ai/okou/issues/45632)) ([a856e01](https://github.com/okou-ai/okou/commit/a856e017d31efccb16e76d8d6bfee1e90336f6f1))

## [0.19.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.19...runner-executor-v0.19.20) (2026-11-06)


### Refactoring

* **test-support:** share borrowed tracing event lookup ([#45595](https://github.com/okou-ai/okou/issues/45595)) ([762d9f0](https://github.com/okou-ai/okou/commit/762d9f09b639963f58a5af7188fbdf3c6c0746f9))

## [0.19.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.18...runner-executor-v0.19.19) (2026-11-06)

## [0.19.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.17...runner-executor-v0.19.18) (2026-11-05)


### Performance Improvements

* **sandbox:** overlap home validation and dns readiness ([#45505](https://github.com/okou-ai/okou/issues/45505)) ([3c39a9b](https://github.com/okou-ai/okou/commit/3c39a9b29e440695f9c522db5e88153631bb4b5a))

## [0.19.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.16...runner-executor-v0.19.17) (2026-11-05)

## [0.19.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.15...runner-executor-v0.19.16) (2026-11-05)


### Refactoring

* **test-support:** centralize asynchronous tracing capture policies ([#45412](https://github.com/okou-ai/okou/issues/45412)) ([754c972](https://github.com/okou-ai/okou/commit/754c9729deefd62bfa5efdb7eba12a551773526a))

## [0.19.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.14...runner-executor-v0.19.15) (2026-11-05)

## [0.19.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.13...runner-executor-v0.19.14) (2026-11-05)

## [0.19.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.12...runner-executor-v0.19.13) (2026-11-05)

## [0.19.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.11...runner-executor-v0.19.12) (2026-11-05)


### Refactoring

* **executor:** share diagnostic exit-code projection ([#45277](https://github.com/okou-ai/okou/issues/45277)) ([b96fa89](https://github.com/okou-ai/okou/commit/b96fa89625931a826284d3fec522eea09a38f319))

## [0.19.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.10...runner-executor-v0.19.11) (2026-11-04)

## [0.19.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.9...runner-executor-v0.19.10) (2026-11-04)

## [0.19.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.8...runner-executor-v0.19.9) (2026-11-04)

## [0.19.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.7...runner-executor-v0.19.8) (2026-11-04)

## [0.19.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.6...runner-executor-v0.19.7) (2026-11-04)


### Refactoring

* **runner:** share execution context test fixture ownership ([#45060](https://github.com/okou-ai/okou/issues/45060)) ([9208ab4](https://github.com/okou-ai/okou/commit/9208ab466aed6992671c9ac4343ebc7b39e43036))


### Performance Improvements

* **runner:** bypass shell setup for fixed instruction preparation ([#45031](https://github.com/okou-ai/okou/issues/45031)) ([57a4b14](https://github.com/okou-ai/okou/commit/57a4b1496559234cd35b93565e135727c00202a9))

## [0.19.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.5...runner-executor-v0.19.6) (2026-11-03)

## [0.19.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.4...runner-executor-v0.19.5) (2026-11-03)

## [0.19.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.3...runner-executor-v0.19.4) (2026-11-03)

## [0.19.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.2...runner-executor-v0.19.3) (2026-11-03)

## [0.19.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.1...runner-executor-v0.19.2) (2026-11-03)

## [0.19.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.19.0...runner-executor-v0.19.1) (2026-11-03)

## [0.19.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.16...runner-executor-v0.19.0) (2026-11-03)


### Features

* **runner:** support connector account binding replacement ([#44759](https://github.com/okou-ai/okou/issues/44759)) ([559aa9f](https://github.com/okou-ai/okou/commit/559aa9f92e275444ae31a317a656e95bc2db2910))


### Refactoring

* **runner:** reuse applied instructions and normalize claim storage ([#44702](https://github.com/okou-ai/okou/issues/44702)) ([0265020](https://github.com/okou-ai/okou/commit/0265020ba6235f07e0a03027826c336cceeee4eb))

## [0.18.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.15...runner-executor-v0.18.16) (2026-11-02)


### Bug Fixes

* **runner:** preserve guest preparation on user cancellation ([#44719](https://github.com/okou-ai/okou/issues/44719)) ([d59586e](https://github.com/okou-ai/okou/commit/d59586ea87dde47e3f100f47d51666db4f0c2f96))

## [0.18.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.14...runner-executor-v0.18.15) (2026-11-02)


### Refactoring

* **runner:** retire orphaned guest file compression transport ([#44713](https://github.com/okou-ai/okou/issues/44713)) ([5dc1d17](https://github.com/okou-ai/okou/commit/5dc1d17b797535c5e154a6cf5960534363966fe0))

## [0.18.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.13...runner-executor-v0.18.14) (2026-11-02)

## [0.18.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.12...runner-executor-v0.18.13) (2026-11-02)


### Refactoring

* **runner:** unify content bundle caching through storage planning ([#44595](https://github.com/okou-ai/okou/issues/44595)) ([71bb2b9](https://github.com/okou-ai/okou/commit/71bb2b9ff1b61f769497d6af79af182dbf510209))

## [0.18.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.11...runner-executor-v0.18.12) (2026-11-02)

## [0.18.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.10...runner-executor-v0.18.11) (2026-11-02)

## [0.18.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.9...runner-executor-v0.18.10) (2026-11-01)


### Refactoring

* **rust:** consolidate remaining test modules ([#44510](https://github.com/okou-ai/okou/issues/44510)) ([118202f](https://github.com/okou-ai/okou/commit/118202f39eea0d0872205d09a1ef19f90882fad9))
* **rust:** use native utf-8 boundary rounding ([#44532](https://github.com/okou-ai/okou/issues/44532)) ([7e7eb67](https://github.com/okou-ai/okou/commit/7e7eb6773786732ac409ff513b6e164c36493895))

## [0.18.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.8...runner-executor-v0.18.9) (2026-11-01)

## [0.18.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.7...runner-executor-v0.18.8) (2026-11-01)

## [0.18.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.6...runner-executor-v0.18.7) (2026-10-31)

## [0.18.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.5...runner-executor-v0.18.6) (2026-10-31)

## [0.18.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.4...runner-executor-v0.18.5) (2026-10-31)

## [0.18.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.3...runner-executor-v0.18.4) (2026-10-31)


### Refactoring

* **runner:** retire legacy content delivery ([#44383](https://github.com/okou-ai/okou/issues/44383)) ([aa52387](https://github.com/okou-ai/okou/commit/aa52387e9a4e19abdae3d5ab7a7be54f6b10fafd))

## [0.18.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.2...runner-executor-v0.18.3) (2026-10-31)

## [0.18.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.1...runner-executor-v0.18.2) (2026-10-30)

## [0.18.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.18.0...runner-executor-v0.18.1) (2026-10-30)


### Bug Fixes

* reuse storage archive delivery for content bundles ([#44340](https://github.com/okou-ai/okou/issues/44340)) ([24073bf](https://github.com/okou-ai/okou/commit/24073bf2f0df9edce9625b89fa0a06af356e92ec))

## [0.18.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.17.4...runner-executor-v0.18.0) (2026-10-30)


### Features

* activate hash-addressed content bundle claims ([#44319](https://github.com/okou-ai/okou/issues/44319)) ([8c5dde4](https://github.com/okou-ai/okou/commit/8c5dde4aba9158e9bb946c391923e8a2b666cd44))

## [0.17.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.17.3...runner-executor-v0.17.4) (2026-10-30)

## [0.17.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.17.2...runner-executor-v0.17.3) (2026-10-30)

## [0.17.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.17.1...runner-executor-v0.17.2) (2026-10-30)

## [0.17.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.17.0...runner-executor-v0.17.1) (2026-10-30)

## [0.17.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.16.5...runner-executor-v0.17.0) (2026-10-30)


### Features

* prepare content-addressed instruction and workflow bundles ([#44189](https://github.com/okou-ai/okou/issues/44189)) ([fc8f994](https://github.com/okou-ai/okou/commit/fc8f99468cc7946843620ff655ae22c09f9cb2ae))

## [0.16.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.16.4...runner-executor-v0.16.5) (2026-10-30)

## [0.16.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.16.3...runner-executor-v0.16.4) (2026-10-29)


### Refactoring

* remove outlook chat mail feature switch ([#44040](https://github.com/okou-ai/okou/issues/44040)) ([685f0d1](https://github.com/okou-ai/okou/commit/685f0d10e07c044f9987fa5e0a4552f3241a196b))

## [0.16.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.16.2...runner-executor-v0.16.3) (2026-10-29)

## [0.16.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.16.1...runner-executor-v0.16.2) (2026-10-29)

## [0.16.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.16.0...runner-executor-v0.16.1) (2026-10-29)

## [0.16.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.47...runner-executor-v0.16.0) (2026-10-29)


### Features

* support outlook mail review in chat ([#43751](https://github.com/okou-ai/okou/issues/43751)) ([d4a01db](https://github.com/okou-ai/okou/commit/d4a01dbac178e4d112e2e88aeb9a515aeb5560d9))


### Bug Fixes

* **runner:** unify predecessor home discovery and bounded routing ([#43655](https://github.com/okou-ai/okou/issues/43655)) ([2c512a7](https://github.com/okou-ai/okou/commit/2c512a7542a0adbf22d72e278dc8acdd52a10a6c))


### Performance Improvements

* prepare metadata-only workflow claims and downloads ([#43667](https://github.com/okou-ai/okou/issues/43667)) ([6fd2905](https://github.com/okou-ai/okou/commit/6fd29050029b5a521f75d0500e9876a11649afe6)) [#43642](https://github.com/okou-ai/okou/issues/43642)

## [0.15.47](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.46...runner-executor-v0.15.47) (2026-10-28)

## [0.15.46](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.45...runner-executor-v0.15.46) (2026-10-28)

## [0.15.45](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.44...runner-executor-v0.15.45) (2026-10-27)


### Performance Improvements

* **runner:** batch workflow document publication and application ([#43510](https://github.com/okou-ai/okou/issues/43510)) ([74cce31](https://github.com/okou-ai/okou/commit/74cce31a39c11dbfd04c263d7386216e99485011))

## [0.15.44](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.43...runner-executor-v0.15.44) (2026-10-27)


### Documentation

* **runner:** clarify startup concurrency through agent readiness ([#43486](https://github.com/okou-ai/okou/issues/43486)) ([2047572](https://github.com/okou-ai/okou/commit/2047572de906f2fd3f1a2b325c1e6eaf19f3f0dc))


### Refactoring

* **runner-executor:** own failed preparation retirement ([#43442](https://github.com/okou-ai/okou/issues/43442)) ([4814a07](https://github.com/okou-ai/okou/commit/4814a07962a44763f9f7e6862e92a8b24af24fe6))

## [0.15.43](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.42...runner-executor-v0.15.43) (2026-10-27)

## [0.15.42](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.41...runner-executor-v0.15.42) (2026-10-27)

## [0.15.41](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.40...runner-executor-v0.15.41) (2026-10-27)


### Refactoring

* **runner-executor:** reuse fresh preparation failure outcomes ([#43359](https://github.com/okou-ai/okou/issues/43359)) ([883349a](https://github.com/okou-ai/okou/commit/883349aed8cb751d4fc341e1f34dcefa639c7ebd))

## [0.15.40](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.39...runner-executor-v0.15.40) (2026-10-27)

## [0.15.39](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.38...runner-executor-v0.15.39) (2026-10-27)

## [0.15.38](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.37...runner-executor-v0.15.38) (2026-10-26)


### Performance Improvements

* **runner-executor:** encode secret values into one payload buffer ([#43177](https://github.com/okou-ai/okou/issues/43177)) ([41177b1](https://github.com/okou-ai/okou/commit/41177b13c0e655b55e9dc4712b5c4520c32b35fc))

## [0.15.37](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.36...runner-executor-v0.15.37) (2026-10-26)

## [0.15.36](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.35...runner-executor-v0.15.36) (2026-10-26)


### Performance Improvements

* **runner-executor:** encode validated storage payloads per batch ([#43099](https://github.com/okou-ai/okou/issues/43099)) ([6b8bf73](https://github.com/okou-ai/okou/commit/6b8bf73c0148dead786b8ecd48caefa5e2c9947e))

## [0.15.35](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.34...runner-executor-v0.15.35) (2026-10-26)

## [0.15.34](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.33...runner-executor-v0.15.34) (2026-10-26)

## [0.15.33](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.32...runner-executor-v0.15.33) (2026-10-26)


### Refactoring

* **guest-contracts:** retire obsolete event-upload failure class ([#43010](https://github.com/okou-ai/okou/issues/43010)) ([9baa346](https://github.com/okou-ai/okou/commit/9baa346113c4e0b241ae71579b3019f5361c9364))


### Performance Improvements

* **runner:** batch instruction sources with bootstrap files ([#43021](https://github.com/okou-ai/okou/issues/43021)) ([929b0c4](https://github.com/okou-ai/okou/commit/929b0c4ebb8730bb795478d218202c3424e82879))

## [0.15.32](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.31...runner-executor-v0.15.32) (2026-10-26)

## [0.15.31](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.30...runner-executor-v0.15.31) (2026-10-26)


### Bug Fixes

* **runner-executor:** size decoded storage batches without input copies ([#42934](https://github.com/okou-ai/okou/issues/42934)) ([1269306](https://github.com/okou-ai/okou/commit/1269306b4437ac222d6bc78adc9a2c46e745b40f))

## [0.15.30](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.29...runner-executor-v0.15.30) (2026-10-25)

## [0.15.29](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.28...runner-executor-v0.15.29) (2026-10-25)

## [0.15.28](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.27...runner-executor-v0.15.28) (2026-10-25)

## [0.15.27](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.26...runner-executor-v0.15.27) (2026-10-25)

## [0.15.26](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.25...runner-executor-v0.15.26) (2026-10-25)

## [0.15.25](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.24...runner-executor-v0.15.25) (2026-10-24)

## [0.15.24](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.23...runner-executor-v0.15.24) (2026-10-24)


### Performance Improvements

* **runner:** pack and migrate decoded cache payloads ([#42706](https://github.com/okou-ai/okou/issues/42706)) ([794505c](https://github.com/okou-ai/okou/commit/794505c65589d18c4900e40e90fd9d678e54c0d5))

## [0.15.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.22...runner-executor-v0.15.23) (2026-10-23)

## [0.15.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.21...runner-executor-v0.15.22) (2026-10-23)

## [0.15.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.20...runner-executor-v0.15.21) (2026-10-23)


### Refactoring

* **workflows:** prepare attachments outside storage ([#42563](https://github.com/okou-ai/okou/issues/42563)) ([c2d0e48](https://github.com/okou-ai/okou/commit/c2d0e488e938512e55dce8ab199046a7f16d7b1c))

## [0.15.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.19...runner-executor-v0.15.20) (2026-10-23)


### Refactoring

* remove remaining retired pi memory contracts ([#42544](https://github.com/okou-ai/okou/issues/42544)) ([f61b214](https://github.com/okou-ai/okou/commit/f61b21485c8c369277aaa5ea89296879d838e1c6))

## [0.15.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.18...runner-executor-v0.15.19) (2026-10-23)

## [0.15.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.17...runner-executor-v0.15.18) (2026-10-23)


### Documentation

* **rust:** clarify process-local pre-spawn admission ([#42524](https://github.com/okou-ai/okou/issues/42524)) ([906dc38](https://github.com/okou-ai/okou/commit/906dc3820ed7ed9a90e11ceb36b73f78a9800da2))

## [0.15.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.16...runner-executor-v0.15.17) (2026-10-23)

## [0.15.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.15...runner-executor-v0.15.16) (2026-10-23)

## [0.15.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.14...runner-executor-v0.15.15) (2026-10-23)

## [0.15.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.13...runner-executor-v0.15.14) (2026-10-23)


### Refactoring

* remove retired pi memory storage and compatibility ([#42397](https://github.com/okou-ai/okou/issues/42397)) ([3f7e13b](https://github.com/okou-ai/okou/commit/3f7e13b76f0ea1d4ac1ff39a1f240a7af19dc1ad))

## [0.15.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.12...runner-executor-v0.15.13) (2026-10-22)

## [0.15.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.11...runner-executor-v0.15.12) (2026-10-22)

## [0.15.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.10...runner-executor-v0.15.11) (2026-10-22)


### Bug Fixes

* **runner:** recover disk-full startup through blank and cold ([#42289](https://github.com/okou-ai/okou/issues/42289)) ([b7a350a](https://github.com/okou-ai/okou/commit/b7a350adb56582cb54d7dfcbc22ec34a224bd162))

## [0.15.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.9...runner-executor-v0.15.10) (2026-10-22)


### Bug Fixes

* **runner:** reclaim disposable caches after bootstrap disk exhaustion ([#42225](https://github.com/okou-ai/okou/issues/42225)) ([cbe68e7](https://github.com/okou-ai/okou/commit/cbe68e780c1565d43e2fa32491e1350d47355229))

## [0.15.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.8...runner-executor-v0.15.9) (2026-10-22)

## [0.15.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.7...runner-executor-v0.15.8) (2026-10-22)

## [0.15.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.6...runner-executor-v0.15.7) (2026-10-22)

## [0.15.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.5...runner-executor-v0.15.6) (2026-10-22)

## [0.15.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.4...runner-executor-v0.15.5) (2026-10-21)


### Refactoring

* **runner:** retire scheduling history generation identity ([#41998](https://github.com/okou-ai/okou/issues/41998)) ([39dbd2a](https://github.com/okou-ai/okou/commit/39dbd2a10242e3e1d9241d8b81c034258f10f842))

## [0.15.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.3...runner-executor-v0.15.4) (2026-10-21)

## [0.15.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.2...runner-executor-v0.15.3) (2026-10-21)


### Bug Fixes

* **runner:** report event delivery response observations ([#41984](https://github.com/okou-ai/okou/issues/41984)) ([475bb68](https://github.com/okou-ai/okou/commit/475bb6814312a44d248c696149dfae0364418dd7))

## [0.15.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.1...runner-executor-v0.15.2) (2026-10-21)


### Refactoring

* **runner-executor:** own terminal prefetch process completion ([#41963](https://github.com/okou-ai/okou/issues/41963)) ([5db1c28](https://github.com/okou-ai/okou/commit/5db1c28dd4e55dcbaffef2ddd766e8338b49a7ed))

## [0.15.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.15.0...runner-executor-v0.15.1) (2026-10-21)

## [0.15.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.22...runner-executor-v0.15.0) (2026-10-20)


### Features

* **runner:** track resource producers and prepare source matching ([#41900](https://github.com/okou-ai/okou/issues/41900)) ([f762cad](https://github.com/okou-ai/okou/commit/f762cada760922b815c9ad6d32012be39c5a3c08))

## [0.14.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.21...runner-executor-v0.14.22) (2026-10-20)


### Refactoring

* retire agent instruction storage ([#41860](https://github.com/okou-ai/okou/issues/41860)) ([b4a90a6](https://github.com/okou-ai/okou/commit/b4a90a6b3f79527f91836df6a2bcc8fe81c622e8))

## [0.14.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.20...runner-executor-v0.14.21) (2026-10-20)


### Refactoring

* retire sandbox file debugging stack ([#41808](https://github.com/okou-ai/okou/issues/41808)) ([430cb92](https://github.com/okou-ai/okou/commit/430cb92b5431e1554d0a1dceed6d9cfb27762921))

## [0.14.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.19...runner-executor-v0.14.20) (2026-10-20)

## [0.14.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.18...runner-executor-v0.14.19) (2026-10-20)

## [0.14.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.17...runner-executor-v0.14.18) (2026-10-20)

## [0.14.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.16...runner-executor-v0.14.17) (2026-10-20)


### Bug Fixes

* **runner:** attribute nested codex child oom kills ([#41641](https://github.com/okou-ai/okou/issues/41641)) ([ff587f5](https://github.com/okou-ai/okou/commit/ff587f591fbf75370f90ab510b7e1dea03a16df0))

## [0.14.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.15...runner-executor-v0.14.16) (2026-10-19)


### Refactoring

* prepare database-backed agent instructions ([#41393](https://github.com/okou-ai/okou/issues/41393)) ([da0dc9c](https://github.com/okou-ai/okou/commit/da0dc9cd1b21ecdd91200fb1cad8600ee5fdfd29))

## [0.14.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.14...runner-executor-v0.14.15) (2026-10-19)


### Refactoring

* **runner-executor:** share pre-spawn cancellation reporting ([#41401](https://github.com/okou-ai/okou/issues/41401)) ([9774313](https://github.com/okou-ai/okou/commit/97743130583b526f819a02ba0390a49b469a7a23))

## [0.14.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.13...runner-executor-v0.14.14) (2026-10-19)

## [0.14.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.12...runner-executor-v0.14.13) (2026-10-19)

## [0.14.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.11...runner-executor-v0.14.12) (2026-10-19)


### Bug Fixes

* **runner:** preserve codex subscription reconnect outcomes ([#41201](https://github.com/okou-ai/okou/issues/41201)) ([f359e10](https://github.com/okou-ai/okou/commit/f359e10a52ad666904a28c2c0641fba175a22631))

## [0.14.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.10...runner-executor-v0.14.11) (2026-10-19)

## [0.14.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.9...runner-executor-v0.14.10) (2026-10-19)

## [0.14.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.8...runner-executor-v0.14.9) (2026-10-19)


### Refactoring

* **runner-executor:** converge fallback storage failure cleanup ([#41065](https://github.com/okou-ai/okou/issues/41065)) ([7866dd8](https://github.com/okou-ai/okou/commit/7866dd85f436bdadd3c2563b823415eeaf139a40))
* **runner-executor:** converge fresh post-start failure cleanup ([#41033](https://github.com/okou-ai/okou/issues/41033)) ([ba50bf6](https://github.com/okou-ai/okou/commit/ba50bf63c4588d1a44bb11b32b27ef0ce1b7dfdb))

## [0.14.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.7...runner-executor-v0.14.8) (2026-10-17)

## [0.14.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.6...runner-executor-v0.14.7) (2026-10-17)


### Bug Fixes

* **runner:** enforce captured openrouter presets before auth ([#40884](https://github.com/okou-ai/okou/issues/40884)) ([1d2a780](https://github.com/okou-ai/okou/commit/1d2a780d35d7a8b2b5ceab760321470d8e06c489))

## [0.14.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.5...runner-executor-v0.14.6) (2026-10-17)

## [0.14.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.4...runner-executor-v0.14.5) (2026-10-17)


### Refactoring

* **runner-executor:** own stdout drain stop lifetime ([#40837](https://github.com/okou-ai/okou/issues/40837)) ([6bb408e](https://github.com/okou-ai/okou/commit/6bb408e346532034320fe4e37f98ed776d6bcff2))

## [0.14.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.3...runner-executor-v0.14.4) (2026-10-17)


### Refactoring

* remove expired deployment compatibility ([#40811](https://github.com/okou-ai/okou/issues/40811)) ([b53e5a5](https://github.com/okou-ai/okou/commit/b53e5a5fc6437b2b15412d21a42d90344c18191f))
* **runner-executor:** retain active-input task custody ([#40821](https://github.com/okou-ai/okou/issues/40821)) ([f612914](https://github.com/okou-ai/okou/commit/f6129144ffb614fde97a27fcd0db9620ac3700f1))

## [0.14.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.2...runner-executor-v0.14.3) (2026-10-16)

## [0.14.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.1...runner-executor-v0.14.2) (2026-10-16)

## [0.14.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.14.0...runner-executor-v0.14.1) (2026-10-16)

## [0.14.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.12...runner-executor-v0.14.0) (2026-10-16)


### Features

* **remote:** explain vnc failures with retained source evidence ([#40669](https://github.com/okou-ai/okou/issues/40669)) ([07b1a90](https://github.com/okou-ai/okou/commit/07b1a902af74b7a3ebde6434b86e4efb35b1de7e))

## [0.13.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.11...runner-executor-v0.13.12) (2026-10-16)


### Refactoring

* **runner-executor:** share executor start telemetry initialization ([#40613](https://github.com/okou-ai/okou/issues/40613)) ([5f98eac](https://github.com/okou-ai/okou/commit/5f98eac805c2e74d2f3c5c69787a11f62ea16ecf))

## [0.13.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.10...runner-executor-v0.13.11) (2026-10-16)

## [0.13.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.9...runner-executor-v0.13.10) (2026-10-16)


### Refactoring

* **runner-executor:** pair codex prefetch process custody ([#40562](https://github.com/okou-ai/okou/issues/40562)) ([c2d2847](https://github.com/okou-ai/okou/commit/c2d2847f99c7b8427b2df5b66fd61a7debb0dffd))

## [0.13.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.8...runner-executor-v0.13.9) (2026-10-16)


### Refactoring

* retire session history archive protocol ([#40528](https://github.com/okou-ai/okou/issues/40528)) ([1e9a4cf](https://github.com/okou-ai/okou/commit/1e9a4cf4fa6fb43dad8fad1caedc480df0ef7a41))

## [0.13.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.7...runner-executor-v0.13.8) (2026-10-16)


### Bug Fixes

* **runner:** preserve unused home cache until seed handoff ([#40467](https://github.com/okou-ai/okou/issues/40467)) ([3af329d](https://github.com/okou-ai/okou/commit/3af329d2001560a53ec2525e6c4cc9e9c375c6ae))

## [0.13.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.6...runner-executor-v0.13.7) (2026-10-15)

## [0.13.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.5...runner-executor-v0.13.6) (2026-10-15)

## [0.13.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.4...runner-executor-v0.13.5) (2026-10-15)

## [0.13.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.3...runner-executor-v0.13.4) (2026-10-15)

## [0.13.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.2...runner-executor-v0.13.3) (2026-10-15)


### Refactoring

* **pi:** always use the runner-bundled cli ([#40232](https://github.com/okou-ai/okou/issues/40232)) ([dfff160](https://github.com/okou-ai/okou/commit/dfff1605013103371cd90962ee5b54c80fc93140))

## [0.13.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.1...runner-executor-v0.13.2) (2026-10-15)


### Documentation

* **rust:** correct completion reuse metadata documentation ([#40278](https://github.com/okou-ai/okou/issues/40278)) ([2534320](https://github.com/okou-ai/okou/commit/25343206017d857cb6dc473d15f7a0be3ec48a61))


### Refactoring

* **remote:** share assignment-owned native network resources ([#40243](https://github.com/okou-ai/okou/issues/40243)) ([4cbbd49](https://github.com/okou-ai/okou/commit/4cbbd4991faf6a1771c2f4cab6e187cc3e544e17))
* **runner:** consolidate home reuse observations ([#40207](https://github.com/okou-ai/okou/issues/40207)) ([2511826](https://github.com/okou-ai/okou/commit/25118260fc61ef6317a98dda0194b0fb9a11f5fa))

## [0.13.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.13.0...runner-executor-v0.13.1) (2026-10-15)

## [0.13.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.12.0...runner-executor-v0.13.0) (2026-10-15)


### Features

* **runner:** record cache routing and inventory outcomes ([#40171](https://github.com/okou-ai/okou/issues/40171)) ([8d94f8f](https://github.com/okou-ai/okou/commit/8d94f8f0b601173b3fe6cb5431f48cb916959226))

## [0.12.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.11.0...runner-executor-v0.12.0) (2026-10-15)


### Features

* continue threads through retained native sandbox history ([#40048](https://github.com/okou-ai/okou/issues/40048)) ([2b6ff73](https://github.com/okou-ai/okou/commit/2b6ff735fcfb0d4f5baf5fd131bcc10ae8a325d3))
* **runner:** record first-run context and actual home reuse ([#39955](https://github.com/okou-ai/okou/issues/39955)) ([f0577eb](https://github.com/okou-ai/okou/commit/f0577ebc54bdb82e28c225184a7a084080054afd))
* **runner:** record home outcomes through sandbox operations ([#40086](https://github.com/okou-ai/okou/issues/40086)) ([4118750](https://github.com/okou-ai/okou/commit/4118750fb48f30654288719da44c30ae8dc08a68))


### Bug Fixes

* **runner:** align task oom priority and correct runtime attribution ([#40068](https://github.com/okou-ai/okou/issues/40068)) ([b94851a](https://github.com/okou-ai/okou/commit/b94851a584b74d0edfbd53e46576cb66ff753c64))


### Refactoring

* retire legacy run reuse outcome metadata ([#40102](https://github.com/okou-ai/okou/issues/40102)) ([005af49](https://github.com/okou-ai/okou/commit/005af4965ced3ca60293140d6ede62ec5acaeaeb))

## [0.11.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.23...runner-executor-v0.11.0) (2026-10-14)


### Features

* persist sandbox startup path on agent runs ([#39972](https://github.com/okou-ai/okou/issues/39972)) ([db59569](https://github.com/okou-ai/okou/commit/db595699439f7f221fb5df8b9eba14a9a4faac73))

## [0.10.23](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.22...runner-executor-v0.10.23) (2026-10-14)

## [0.10.22](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.21...runner-executor-v0.10.22) (2026-10-14)


### Refactoring

* **rust:** share raw http fixtures across runner domains ([#40010](https://github.com/okou-ai/okou/issues/40010)) ([bc8950d](https://github.com/okou-ai/okou/commit/bc8950d2cb9217419e0fce358dccf2d028b25076))

## [0.10.21](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.20...runner-executor-v0.10.21) (2026-10-14)

## [0.10.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.19...runner-executor-v0.10.20) (2026-10-14)


### Bug Fixes

* **runner:** attribute guest-control closure after cancellation ([#39958](https://github.com/okou-ai/okou/issues/39958)) ([dfe813b](https://github.com/okou-ai/okou/commit/dfe813bc829a208cb75225488173fac39e0ac0a7))

## [0.10.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.18...runner-executor-v0.10.19) (2026-10-14)

## [0.10.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.17...runner-executor-v0.10.18) (2026-10-14)

## [0.10.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.16...runner-executor-v0.10.17) (2026-10-14)


### Bug Fixes

* **runner:** distinguish blank and cold sandbox startup ([#39847](https://github.com/okou-ai/okou/issues/39847)) ([03a34c1](https://github.com/okou-ai/okou/commit/03a34c1f15dc5f0d807658b7687ad300bbfe90ec))

## [0.10.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.15...runner-executor-v0.10.16) (2026-10-14)

## [0.10.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.14...runner-executor-v0.10.15) (2026-10-13)

## [0.10.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.13...runner-executor-v0.10.14) (2026-10-13)

## [0.10.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.12...runner-executor-v0.10.13) (2026-10-13)

## [0.10.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.11...runner-executor-v0.10.12) (2026-10-13)

## [0.10.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.10...runner-executor-v0.10.11) (2026-10-13)


### Refactoring

* finish retired checkpoint terminology cleanup ([#39682](https://github.com/okou-ai/okou/issues/39682)) ([c45c269](https://github.com/okou-ai/okou/commit/c45c2697daeb0c4dc825fbce66fcc89d888471ed))


### Performance Improvements

* **runner:** keep home cache checkout responsive under disk pressure ([#39686](https://github.com/okou-ai/okou/issues/39686)) ([fd23875](https://github.com/okou-ai/okou/commit/fd23875657a8480aa01b7bd6af22da60d5d7a26d))

## [0.10.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.9...runner-executor-v0.10.10) (2026-10-13)

## [0.10.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.8...runner-executor-v0.10.9) (2026-10-13)

## [0.10.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.7...runner-executor-v0.10.8) (2026-10-13)

## [0.10.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.6...runner-executor-v0.10.7) (2026-10-12)


### Performance Improvements

* **runner:** address home caches independently of rootfs ([#39421](https://github.com/okou-ai/okou/issues/39421)) ([01c57b8](https://github.com/okou-ai/okou/commit/01c57b82a8fd464599460502ae2fd012909792e9))

## [0.10.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.5...runner-executor-v0.10.6) (2026-10-12)


### Refactoring

* **runner-executor:** converge terminal agent-preparation cleanup ([#39405](https://github.com/okou-ai/okou/issues/39405)) ([9c04a88](https://github.com/okou-ai/okou/commit/9c04a88a8b6d2b5001ab762ad06623b468ffbdf6))

## [0.10.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.4...runner-executor-v0.10.5) (2026-10-12)


### Performance Improvements

* **runner:** restore sessions from verified zstd sources ([#39335](https://github.com/okou-ai/okou/issues/39335)) ([42f118d](https://github.com/okou-ai/okou/commit/42f118dd2aa86e9d22a732a67d9f46a053ca32e8))

## [0.10.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.3...runner-executor-v0.10.4) (2026-10-12)


### Performance Improvements

* **runner:** attribute host-side storage apply phases ([#39232](https://github.com/okou-ai/okou/issues/39232)) ([87699ec](https://github.com/okou-ai/okou/commit/87699ec74930a925c53aa653b48cc78ab63e634e))

## [0.10.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.2...runner-executor-v0.10.3) (2026-10-12)

## [0.10.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.1...runner-executor-v0.10.2) (2026-10-12)

## [0.10.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.10.0...runner-executor-v0.10.1) (2026-10-12)


### Bug Fixes

* accept home startup telemetry and attribute rejections ([#39175](https://github.com/okou-ai/okou/issues/39175)) ([acda46d](https://github.com/okou-ai/okou/commit/acda46d74a3bd83fba38e0671cfd606f85ab8401))

## [0.10.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.9.1...runner-executor-v0.10.0) (2026-10-12)


### Features

* **ssh:** integrate native tailscale saved-host transport ([#39018](https://github.com/okou-ai/okou/issues/39018)) ([e8f8c83](https://github.com/okou-ai/okou/commit/e8f8c83186b0d6881c546048b7198f6dd2d96181))


### Refactoring

* **runner-executor:** converge pre-spawn exit cleanup ([#39083](https://github.com/okou-ai/okou/issues/39083)) ([a877797](https://github.com/okou-ai/okou/commit/a877797d84fe928b7314ee2dda31ec94c35084ec))
* **runner:** retire workspace protocol and application sql ([#38837](https://github.com/okou-ai/okou/issues/38837)) ([a932f1f](https://github.com/okou-ai/okou/commit/a932f1f86ae10eb624fa3ff3bccc851ba4809a7e))

## [0.9.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.9.0...runner-executor-v0.9.1) (2026-10-11)

## [0.9.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.8.2...runner-executor-v0.9.0) (2026-10-11)


### Features

* **runner:** complete home cache disk visibility ([#38775](https://github.com/okou-ai/okou/issues/38775)) ([30c5539](https://github.com/okou-ai/okou/commit/30c5539999b0a90dfb693f0cc92c2cd29e6882d2))


### Bug Fixes

* remove retired connector references from app and tests ([#38802](https://github.com/okou-ai/okou/issues/38802)) ([63a43d9](https://github.com/okou-ai/okou/commit/63a43d9219560c0dfe29048b023c7910417a9c50))


### Performance Improvements

* **ci:** exclude audited test modules from runner binary inputs ([#38755](https://github.com/okou-ai/okou/issues/38755)) ([6ca9649](https://github.com/okou-ai/okou/commit/6ca96493c23cbe8d983a0bab2d237900258f57b0))

## [0.8.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.8.1...runner-executor-v0.8.2) (2026-10-10)


### Refactoring

* name native history and pi memory publications explicitly ([#38679](https://github.com/okou-ai/okou/issues/38679)) ([e5b1d4e](https://github.com/okou-ai/okou/commit/e5b1d4ed7bd2f8b54e01352e762e1f9eec5c3a39))
* **runner-storage:** centralize bounded object-download retry scheduling ([#38730](https://github.com/okou-ai/okou/issues/38730)) ([1e78c25](https://github.com/okou-ai/okou/commit/1e78c25bde7f27f07c062f28021f8e656d4dfebb))

## [0.8.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.8.0...runner-executor-v0.8.1) (2026-10-10)

## [0.8.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.7.4...runner-executor-v0.8.0) (2026-10-10)


### Features

* **runner:** retain home images with verified history ([#38498](https://github.com/okou-ai/okou/issues/38498)) ([8b100e4](https://github.com/okou-ai/okou/commit/8b100e433e5933242c418dbfe1c1f3efd15a9b87))


### Bug Fixes

* **runner:** bound active-input shutdown under guest backpressure ([#38591](https://github.com/okou-ai/okou/issues/38591)) ([648671b](https://github.com/okou-ai/okou/commit/648671bd07f959e25864029a81dbab13edef83c7))

## [0.7.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.7.3...runner-executor-v0.7.4) (2026-10-10)

## [0.7.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.7.2...runner-executor-v0.7.3) (2026-10-10)

## [0.7.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.7.1...runner-executor-v0.7.2) (2026-10-10)


### Refactoring

* **pi:** retire unversioned model config execution ([#38449](https://github.com/okou-ai/okou/issues/38449)) ([c628473](https://github.com/okou-ai/okou/commit/c62847319cb3ebbd41259d662f47905a1cb39863))


### Performance Improvements

* **test:** avoid rebuilding owned fixture buffers ([#38450](https://github.com/okou-ai/okou/issues/38450)) ([f5ad1ba](https://github.com/okou-ai/okou/commit/f5ad1ba1e2b4d6745ed80c869bf4fb9b222cfafc))

## [0.7.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.7.0...runner-executor-v0.7.1) (2026-10-09)

## [0.7.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.6.3...runner-executor-v0.7.0) (2026-10-09)


### Features

* **pi:** route openrouter through chat completions behind a switch ([#37987](https://github.com/okou-ai/okou/issues/37987)) ([df136ee](https://github.com/okou-ai/okou/commit/df136ee82546c76d79575e203c7257371ea5b3cb))
* prepare model identity compatibility without switching writes ([#38092](https://github.com/okou-ai/okou/issues/38092)) ([21177df](https://github.com/okou-ai/okou/commit/21177dfd37bc19114098a628a094adb67fb60db0))


### Bug Fixes

* **guest-storage-apply:** fail run preparation on injection errors ([#38070](https://github.com/okou-ai/okou/issues/38070)) ([496599f](https://github.com/okou-ai/okou/commit/496599f7faf42b8c0ae425c7af3eea457a571fd0))
* **runner:** reconcile retained state and scrub terminal private files ([#38153](https://github.com/okou-ai/okou/issues/38153)) ([9824493](https://github.com/okou-ai/okou/commit/9824493f88b89ad219b243438d635e6cd085514b))


### Refactoring

* assemble current run inputs without agent configuration ([#38004](https://github.com/okou-ai/okou/issues/38004)) ([22efd4b](https://github.com/okou-ai/okou/commit/22efd4b6b34872c0585a0d4c3778cb3b59d9d100))
* remove all remaining custom model mode awareness ([#37856](https://github.com/okou-ai/okou/issues/37856)) ([f383835](https://github.com/okou-ai/okou/commit/f3838353ba0455ec7d57dfa2d0974e34a44796ff))
* remove custom provider and gateway traces ([#37890](https://github.com/okou-ai/okou/issues/37890)) ([f59490d](https://github.com/okou-ai/okou/commit/f59490d298d2c0b3c3b903d005846e13524bc59e))
* remove remaining model provider residue ([#37870](https://github.com/okou-ai/okou/issues/37870)) ([a93133b](https://github.com/okou-ai/okou/commit/a93133b0493858a39924a1206ff5a5677e43cad6))

## [0.6.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.6.2...runner-executor-v0.6.3) (2026-10-09)

## [0.6.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.6.1...runner-executor-v0.6.2) (2026-10-09)

## [0.6.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.6.0...runner-executor-v0.6.1) (2026-10-09)


### Bug Fixes

* **runner:** reconcile retained state and scrub terminal private files ([#38153](https://github.com/okou-ai/okou/issues/38153)) ([9824493](https://github.com/okou-ai/okou/commit/9824493f88b89ad219b243438d635e6cd085514b))

## [0.6.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.7...runner-executor-v0.6.0) (2026-10-09)


### Features

* prepare model identity compatibility without switching writes ([#38092](https://github.com/okou-ai/okou/issues/38092)) ([21177df](https://github.com/okou-ai/okou/commit/21177dfd37bc19114098a628a094adb67fb60db0))

## [0.5.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.6...runner-executor-v0.5.7) (2026-10-08)

## [0.5.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.5...runner-executor-v0.5.6) (2026-10-08)


### Bug Fixes

* **guest-storage-apply:** fail run preparation on injection errors ([#38070](https://github.com/okou-ai/okou/issues/38070)) ([496599f](https://github.com/okou-ai/okou/commit/496599f7faf42b8c0ae425c7af3eea457a571fd0))

## [0.5.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.4...runner-executor-v0.5.5) (2026-10-08)


### Refactoring

* assemble current run inputs without agent configuration ([#38004](https://github.com/okou-ai/okou/issues/38004)) ([22efd4b](https://github.com/okou-ai/okou/commit/22efd4b6b34872c0585a0d4c3778cb3b59d9d100))

## [0.5.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.3...runner-executor-v0.5.4) (2026-10-08)

## [0.5.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.2...runner-executor-v0.5.3) (2026-10-07)


### Refactoring

* remove custom provider and gateway traces ([#37890](https://github.com/okou-ai/okou/issues/37890)) ([f59490d](https://github.com/okou-ai/okou/commit/f59490d298d2c0b3c3b903d005846e13524bc59e))

## [0.5.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.1...runner-executor-v0.5.2) (2026-10-07)


### Refactoring

* remove remaining model provider residue ([#37870](https://github.com/okou-ai/okou/issues/37870)) ([a93133b](https://github.com/okou-ai/okou/commit/a93133b0493858a39924a1206ff5a5677e43cad6))

## [0.5.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.5.0...runner-executor-v0.5.1) (2026-10-07)


### Refactoring

* remove all remaining custom model mode awareness ([#37856](https://github.com/okou-ai/okou/issues/37856)) ([f383835](https://github.com/okou-ai/okou/commit/f3838353ba0455ec7d57dfa2d0974e34a44796ff))

## [0.5.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.10...runner-executor-v0.5.0) (2026-10-04)


### Features

* **observability:** log r2 keys only in runner-local info ([#37687](https://github.com/okou-ai/okou/issues/37687)) ([193f547](https://github.com/okou-ai/okou/commit/193f5472860eab1725897d976f25f6b70f3cb1c4))

## [0.4.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.9...runner-executor-v0.4.10) (2026-10-03)

## [0.4.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.8...runner-executor-v0.4.9) (2026-10-03)

## [0.4.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.7...runner-executor-v0.4.8) (2026-10-02)


### Bug Fixes

* **runner-storage:** retry transient archive download failures ([#37557](https://github.com/okou-ai/okou/issues/37557)) ([353e71f](https://github.com/okou-ai/okou/commit/353e71fd9f0c29bbc7718382d49f40f62484e05b))

## [0.4.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.6...runner-executor-v0.4.7) (2026-10-02)

## [0.4.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.5...runner-executor-v0.4.6) (2026-10-01)


### Bug Fixes

* **runner:** restore bounded session history download retries ([#37504](https://github.com/okou-ai/okou/issues/37504)) ([7b5e240](https://github.com/okou-ai/okou/commit/7b5e240ed1fdaaa14755c364c667218d373c9250))

## [0.4.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.4...runner-executor-v0.4.5) (2026-10-01)

## [0.4.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.3...runner-executor-v0.4.4) (2026-10-01)

## [0.4.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.2...runner-executor-v0.4.3) (2026-10-01)

## [0.4.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.1...runner-executor-v0.4.2) (2026-10-01)

## [0.4.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.4.0...runner-executor-v0.4.1) (2026-10-01)

## [0.4.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.3.0...runner-executor-v0.4.0) (2026-09-30)


### Features

* make the database model catalog the model authority ([#37416](https://github.com/okou-ai/okou/issues/37416)) ([7a8cf4d](https://github.com/okou-ai/okou/commit/7a8cf4d005dea492e0375b91ac46bcf3201d902d))

## [0.3.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.7...runner-executor-v0.3.0) (2026-09-30)


### Features

* **runner:** add private run-scoped guest duplex channel ([#37113](https://github.com/okou-ai/okou/issues/37113)) ([5487cfc](https://github.com/okou-ai/okou/commit/5487cfce060b5072409b8a0d944a7d1528ffbd91))

## [0.2.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.6...runner-executor-v0.2.7) (2026-09-30)

## [0.2.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.5...runner-executor-v0.2.6) (2026-09-30)

## [0.2.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.4...runner-executor-v0.2.5) (2026-09-30)

## [0.2.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.3...runner-executor-v0.2.4) (2026-09-30)

## [0.2.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.2...runner-executor-v0.2.3) (2026-09-29)


### Refactoring

* remove retired terra and okou model variants ([#37368](https://github.com/okou-ai/okou/issues/37368)) ([e9a6e7a](https://github.com/okou-ai/okou/commit/e9a6e7a92cf3a408831a392afbc882e714037e22))

## [0.2.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.1...runner-executor-v0.2.2) (2026-09-29)

## [0.2.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.2.0...runner-executor-v0.2.1) (2026-09-29)

## [0.2.0](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.20...runner-executor-v0.2.0) (2026-09-28)


### Features

* finish the unified chat queue release 7 ([#37200](https://github.com/okou-ai/okou/issues/37200)) ([987a08b](https://github.com/okou-ai/okou/commit/987a08b7ac4b8220c3acc7d9b8fc8a9b4ddb46c8))


### Bug Fixes

* **runner:** read steerable input only on start, push, and ably reconnect ([#37232](https://github.com/okou-ai/okou/issues/37232)) ([5a4713a](https://github.com/okou-ai/okou/commit/5a4713ab3fbd39ee99a5a6067880ab7538ab359a))

## [0.1.20](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.19...runner-executor-v0.1.20) (2026-09-28)

## [0.1.19](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.18...runner-executor-v0.1.19) (2026-09-28)


### Refactoring

* **runner:** chat queue release 6 - steer endpoints and sandbox-first pi ([#37175](https://github.com/okou-ai/okou/issues/37175)) ([2ccafb0](https://github.com/okou-ai/okou/commit/2ccafb0e9add22ecefebd62785e7ecafe05a8ea7))

## [0.1.18](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.17...runner-executor-v0.1.18) (2026-09-28)

## [0.1.17](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.16...runner-executor-v0.1.17) (2026-09-27)

## [0.1.16](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.15...runner-executor-v0.1.16) (2026-09-26)

## [0.1.15](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.14...runner-executor-v0.1.15) (2026-09-25)

## [0.1.14](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.13...runner-executor-v0.1.14) (2026-09-25)

## [0.1.13](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.12...runner-executor-v0.1.13) (2026-09-25)

## [0.1.12](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.11...runner-executor-v0.1.12) (2026-09-25)

## [0.1.11](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.10...runner-executor-v0.1.11) (2026-09-25)

## [0.1.10](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.9...runner-executor-v0.1.10) (2026-09-25)

## [0.1.9](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.8...runner-executor-v0.1.9) (2026-09-24)


### Performance Improvements

* **runner:** attribute first claim body chunk wait ([#36747](https://github.com/okou-ai/okou/issues/36747)) ([bb22f6a](https://github.com/okou-ai/okou/commit/bb22f6a8bf717c1b104567028a4d35e4648229b9))

## [0.1.8](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.7...runner-executor-v0.1.8) (2026-09-24)


### Bug Fixes

* **runner:** reject codex backfill timeout sandbox reuse ([#36666](https://github.com/okou-ai/okou/issues/36666)) ([c26dd10](https://github.com/okou-ai/okou/commit/c26dd1068f4f1f6264253014100cff096492246f))

## [0.1.7](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.6...runner-executor-v0.1.7) (2026-09-24)


### Performance Improvements

* **runner:** attribute guest storage batch server time ([#36600](https://github.com/okou-ai/okou/issues/36600)) ([8019ca6](https://github.com/okou-ai/okou/commit/8019ca6775d5873d8fcaa7ee4fbd71de37d79f56))
* **test:** reduce rust coverage fixture overhead ([#36597](https://github.com/okou-ai/okou/issues/36597)) ([b89d4c3](https://github.com/okou-ai/okou/commit/b89d4c3688a8b2f14b03a2dd14a9e6792ae113c0))

## [0.1.6](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.5...runner-executor-v0.1.6) (2026-09-24)


### Performance Improvements

* **runner:** attribute claim response size on both sides ([#36582](https://github.com/okou-ai/okou/issues/36582)) ([954136f](https://github.com/okou-ai/okou/commit/954136fe0a41a917ac49cdb76095075ee6b4f3a4))

## [0.1.5](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.4...runner-executor-v0.1.5) (2026-09-24)

## [0.1.4](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.3...runner-executor-v0.1.4) (2026-09-24)

## [0.1.3](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.2...runner-executor-v0.1.3) (2026-09-24)

## [0.1.2](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.1...runner-executor-v0.1.2) (2026-09-24)


### Refactoring

* **runner:** consolidate shared API transport in provider ([#36447](https://github.com/okou-ai/okou/issues/36447)) ([193d460](https://github.com/okou-ai/okou/commit/193d460a94a242db4958f4a90631800cd9eed3e4))

## [0.1.1](https://github.com/okou-ai/okou/compare/runner-executor-v0.1.0...runner-executor-v0.1.1) (2026-09-23)


### Refactoring

* **runner:** extract runner-executor crate ([#36407](https://github.com/okou-ai/okou/issues/36407)) ([c7f9671](https://github.com/okou-ai/okou/commit/c7f967101042e43b12b244cc1e5de5a15402dad3))


### Performance Improvements

* **runner:** avoid redundant storage payload copy ([#36413](https://github.com/okou-ai/okou/issues/36413)) ([cf8de50](https://github.com/okou-ai/okou/commit/cf8de509095c36bdd1f3ac86a2388b675488a228))
