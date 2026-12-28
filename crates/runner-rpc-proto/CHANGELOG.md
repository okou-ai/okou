# Changelog

## [0.6.4](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.6.3...runner-rpc-proto-v0.6.4) (2026-12-28)


### Bug Fixes

* **runner:** keep completion independent of telemetry and avoid replaying uncertain batches ([#60493](https://github.com/okou-ai/okou/issues/60493)) ([6325673](https://github.com/okou-ai/okou/commit/6325673c16abb1e680f9d6430c3e16b55a0547e0))

## [0.6.3](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.6.2...runner-rpc-proto-v0.6.3) (2026-12-19)


### Performance Improvements

* publish session output from the runner behind a beta switch ([#57816](https://github.com/okou-ai/okou/issues/57816)) ([33b4284](https://github.com/okou-ai/okou/commit/33b4284076d20b76c8f59562f237eef9b14cab17))

## [0.6.2](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.6.1...runner-rpc-proto-v0.6.2) (2026-12-19)


### Performance Improvements

* **runner:** deliver guest and runner telemetry directly to axiom ([#57792](https://github.com/okou-ai/okou/issues/57792)) ([5716c0c](https://github.com/okou-ai/okou/commit/5716c0c47eeeb119f6572c2333a6e5fb75fc9409))

## [0.6.1](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.6.0...runner-rpc-proto-v0.6.1) (2026-12-15)


### Performance Improvements

* **runner:** avoid per-frame payload copies in debug event rpc batches ([#56548](https://github.com/okou-ai/okou/issues/56548)) ([440492d](https://github.com/okou-ai/okou/commit/440492dfaf6dc3ceef88bd0454b67b1c4cc1ee6d))

## [0.6.0](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.5.2...runner-rpc-proto-v0.6.0) (2026-12-09)


### Features

* **sandbox:** add lazy vsock 52002 browser cdp listener ([#55323](https://github.com/okou-ai/okou/issues/55323)) ([208c543](https://github.com/okou-ai/okou/commit/208c5438e91ed088d941d44f77d9c297e8c3e983))

## [0.5.2](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.5.1...runner-rpc-proto-v0.5.2) (2026-12-06)


### Refactoring

* **runner-rpc-proto:** share frame length reads ([#54539](https://github.com/okou-ai/okou/issues/54539)) ([e4aee1e](https://github.com/okou-ai/okou/commit/e4aee1e936be0201d79a09422e5a4d1aedededf7))

## [0.5.1](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.5.0...runner-rpc-proto-v0.5.1) (2026-12-02)


### Performance Improvements

* **runner:** send debug agent events directly to axiom ([#52868](https://github.com/okou-ai/okou/issues/52868)) ([cf4792e](https://github.com/okou-ai/okou/commit/cf4792e3f581b65a691a24eaaa89a535e7a737d4))

## [0.5.0](https://github.com/okou-ai/okou/compare/runner-rpc-proto-v0.4.0...runner-rpc-proto-v0.5.0) (2026-10-16)


### Features

* **remote:** explain vnc failures with retained source evidence ([#40669](https://github.com/okou-ai/okou/issues/40669)) ([07b1a90](https://github.com/okou-ai/okou/commit/07b1a902af74b7a3ebde6434b86e4efb35b1de7e))

## [0.4.0](https://github.com/vm0-ai/vm0/compare/runner-rpc-proto-v0.3.1...runner-rpc-proto-v0.4.0) (2026-09-14)


### Features

* **runner:** add bounded binary guest rpc streaming ([#33879](https://github.com/vm0-ai/vm0/issues/33879)) ([bb81a9c](https://github.com/vm0-ai/vm0/commit/bb81a9ccd884e0dc907bc06c00983c07e7bea95e))

## [0.3.1](https://github.com/vm0-ai/vm0/compare/runner-rpc-proto-v0.3.0...runner-rpc-proto-v0.3.1) (2026-09-09)


### Bug Fixes

* **rpc:** dispatch complete request frames without waiting for eof ([#32821](https://github.com/vm0-ai/vm0/issues/32821)) ([cb025d6](https://github.com/vm0-ai/vm0/commit/cb025d643f9348b2f2a5f8ebc2725fb353c1524f))

## [0.3.0](https://github.com/vm0-ai/vm0/compare/runner-rpc-proto-v0.2.1...runner-rpc-proto-v0.3.0) (2026-09-08)


### Features

* **runner:** add bounded host-owned ssh execution ([#32526](https://github.com/vm0-ai/vm0/issues/32526)) ([7c84eb2](https://github.com/vm0-ai/vm0/commit/7c84eb254233ad62f4482f7213e1b297cc7e8692))

## [0.2.1](https://github.com/vm0-ai/vm0/compare/runner-rpc-proto-v0.2.0...runner-rpc-proto-v0.2.1) (2026-09-07)


### Refactoring

* **rust:** align workspace crate names with responsibilities ([#32307](https://github.com/vm0-ai/vm0/issues/32307)) ([39d81ce](https://github.com/vm0-ai/vm0/commit/39d81cedeb3c324ea48c3190e47ffb6c63bb28d9))

## [0.2.0](https://github.com/vm0-ai/vm0/compare/guest-rpc-proto-v0.1.0...guest-rpc-proto-v0.2.0) (2026-09-07)


### Features

* **rpc:** add generic guest-to-runner transport and sandbox fencing ([#32161](https://github.com/vm0-ai/vm0/issues/32161)) ([847d733](https://github.com/vm0-ai/vm0/commit/847d733315462a73b0aae20f992737b9df289bf9))
