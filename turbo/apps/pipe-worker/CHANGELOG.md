# Changelog

## [1.5.0](https://github.com/okou-ai/okou/compare/pipe-worker-v1.4.0...pipe-worker-v1.5.0) (2026-12-16)


### Features

* move node presence, wakes and signaling to pipe durable objects ([#56820](https://github.com/okou-ai/okou/issues/56820)) ([ad4793b](https://github.com/okou-ai/okou/commit/ad4793b06a1b48fc3092b90fd1b74d81337d6bf7))

## [1.4.0](https://github.com/okou-ai/okou/compare/pipe-worker-v1.3.0...pipe-worker-v1.4.0) (2026-12-13)


### Features

* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))

## [1.3.0](https://github.com/okou-ai/okou/compare/pipe-worker-v1.2.0...pipe-worker-v1.3.0) (2026-12-13)


### Features

* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))

## [1.2.0](https://github.com/okou-ai/okou/compare/pipe-worker-v1.1.0...pipe-worker-v1.2.0) (2026-12-12)


### Features

* show live agent context in the chat sidebar ([#55886](https://github.com/okou-ai/okou/issues/55886)) ([ece73dc](https://github.com/okou-ai/okou/commit/ece73dc2a9966621a189d2638b0f6c5e357d180d))

## [1.1.0](https://github.com/okou-ai/okou/compare/pipe-worker-v1.0.1...pipe-worker-v1.1.0) (2026-12-12)


### Features

* unify node tunnels and publish sandbox services ([#55809](https://github.com/okou-ai/okou/issues/55809)) ([816fe57](https://github.com/okou-ai/okou/commit/816fe57a55e84dbe1c191de8484815197c4270d9))

## [1.0.1](https://github.com/okou-ai/okou/compare/pipe-worker-v1.0.0...pipe-worker-v1.0.1) (2026-12-12)


### Refactoring

* replace custom node tunnel multiplexing with yamux ([#55770](https://github.com/okou-ai/okou/issues/55770)) ([78c028b](https://github.com/okou-ai/okou/commit/78c028b6c9bc53244f9900f352a2b8b4d511d2e4))

## [1.0.0](https://github.com/okou-ai/okou/compare/pipe-worker-v0.4.0...pipe-worker-v1.0.0) (2026-12-09)


### ⚠ BREAKING CHANGES

* **gateway:** Existing `okou-gateway` logins must upgrade and re-run `okou-gateway login` to enroll a per-host credential. `POST /api/computer-use/shell/pipes` and `pipe-worker` require v3 role- and port-bound grants (`port`, `clientSig`, `hostSig`) with a 1-hour maximum lifetime, and `pipe-host` reads the signed URL from stdin instead of argv.

### Features

* **gateway:** enforce per-host credentials, active revocation, and hardened pipe grants ([#55135](https://github.com/okou-ai/okou/issues/55135)) ([4cbd34e](https://github.com/okou-ai/okou/commit/4cbd34edb99ea62e0badc0d681244dc0a52c4c6e))

## [0.4.0](https://github.com/okou-ai/okou/compare/pipe-worker-v0.3.0...pipe-worker-v0.4.0) (2026-12-08)


### Features

* **pipe-worker:** add subject-bound grants and observability summary logs ([#55100](https://github.com/okou-ai/okou/issues/55100)) ([b8e855f](https://github.com/okou-ai/okou/commit/b8e855f9d502f189e42db023d7cf5e817ad7b50b))

## [0.3.0](https://github.com/okou-ai/okou/compare/pipe-worker-v0.2.0...pipe-worker-v0.3.0) (2026-12-07)


### Features

* authenticate okou pipe relay connections ([#54822](https://github.com/okou-ai/okou/issues/54822)) ([c08a62a](https://github.com/okou-ai/okou/commit/c08a62a1c0952f5620b912dab0015fe57be7b905))

## [0.2.0](https://github.com/okou-ai/okou/compare/pipe-worker-v0.1.0...pipe-worker-v0.2.0) (2026-12-07)


### Features

* **cli:** add okou pipe tcp tunnel to desktop computers ([#54696](https://github.com/okou-ai/okou/issues/54696)) ([b0a3f5d](https://github.com/okou-ai/okou/commit/b0a3f5d72d2a0487e23e2d18cf4c96ed712978e8))
* **pipe-worker:** auto-deploy pipe worker via release-please ([#54737](https://github.com/okou-ai/okou/issues/54737)) ([464934c](https://github.com/okou-ai/okou/commit/464934cc72198a461a34652fc97216d39bf5f76c))
