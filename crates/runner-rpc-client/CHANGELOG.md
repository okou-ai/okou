# Changelog

## [0.6.5](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.6.4...runner-rpc-client-v0.6.5) (2026-12-28)


### Bug Fixes

* **runner:** keep completion independent of telemetry and avoid replaying uncertain batches ([#60493](https://github.com/okou-ai/okou/issues/60493)) ([6325673](https://github.com/okou-ai/okou/commit/6325673c16abb1e680f9d6430c3e16b55a0547e0))

## [0.6.4](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.6.3...runner-rpc-client-v0.6.4) (2026-12-19)

## [0.6.3](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.6.2...runner-rpc-client-v0.6.3) (2026-12-19)

## [0.6.2](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.6.1...runner-rpc-client-v0.6.2) (2026-12-15)

## [0.6.1](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.6.0...runner-rpc-client-v0.6.1) (2026-12-13)


### Bug Fixes

* **guest-agent:** use the standard runner rpc client for final diagnostics ([#55954](https://github.com/okou-ai/okou/issues/55954)) ([d25a44b](https://github.com/okou-ai/okou/commit/d25a44bea104bc1dd681b011149288ca72394611))

## [0.6.0](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.7...runner-rpc-client-v0.6.0) (2026-12-10)


### Features

* **cli:** attach managed browsers through runner rpc ([#55413](https://github.com/okou-ai/okou/issues/55413)) ([485c9f4](https://github.com/okou-ai/okou/commit/485c9f4b3dd9c293f62e9b257235a55f5e130db1))

## [0.5.7](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.6...runner-rpc-client-v0.5.7) (2026-12-09)

## [0.5.6](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.5...runner-rpc-client-v0.5.6) (2026-12-06)


### Refactoring

* **runner-rpc-client:** share host response error classification ([#54512](https://github.com/okou-ai/okou/issues/54512)) ([4515f04](https://github.com/okou-ai/okou/commit/4515f043942834f6754a9ca8dda041260e3060a9))

## [0.5.5](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.4...runner-rpc-client-v0.5.5) (2026-12-02)


### Performance Improvements

* **runner:** send debug agent events directly to axiom ([#52868](https://github.com/okou-ai/okou/issues/52868)) ([cf4792e](https://github.com/okou-ai/okou/commit/cf4792e3f581b65a691a24eaaa89a535e7a737d4))

## [0.5.4](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.3...runner-rpc-client-v0.5.4) (2026-11-24)


### Refactoring

* **runner-rpc:** share terminal response publication ([#50415](https://github.com/okou-ai/okou/issues/50415)) ([502e0d1](https://github.com/okou-ai/okou/commit/502e0d1cf6a285cddf04bb2819f4bf0295f3cfab))

## [0.5.3](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.2...runner-rpc-client-v0.5.3) (2026-11-13)


### Refactoring

* **rust:** delegate raw socket creation to owned apis ([#47077](https://github.com/okou-ai/okou/issues/47077)) ([355af4a](https://github.com/okou-ai/okou/commit/355af4a8b3e17e8fc02b8caf5b4cad30eb94e0cd))

## [0.5.2](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.1...runner-rpc-client-v0.5.2) (2026-10-23)


### Refactoring

* **runner-rpc-client:** share terminal response classification ([#42529](https://github.com/okou-ai/okou/issues/42529)) ([54ee1b4](https://github.com/okou-ai/okou/commit/54ee1b4a997d2621ebaeab871727c228362343ee))

## [0.5.1](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.5.0...runner-rpc-client-v0.5.1) (2026-10-20)


### Refactoring

* **runner-rpc-client:** share request dispatch ownership ([#41571](https://github.com/okou-ai/okou/issues/41571)) ([629cc33](https://github.com/okou-ai/okou/commit/629cc3360c0a315797fced5e3cba42e2c7ca0962))

## [0.5.0](https://github.com/okou-ai/okou/compare/runner-rpc-client-v0.4.0...runner-rpc-client-v0.5.0) (2026-10-16)


### Features

* **remote:** explain vnc failures with retained source evidence ([#40669](https://github.com/okou-ai/okou/issues/40669)) ([07b1a90](https://github.com/okou-ai/okou/commit/07b1a902af74b7a3ebde6434b86e4efb35b1de7e))

## [0.4.0](https://github.com/vm0-ai/vm0/compare/runner-rpc-client-v0.3.1...runner-rpc-client-v0.4.0) (2026-09-14)


### Features

* **runner:** add bounded binary guest rpc streaming ([#33879](https://github.com/vm0-ai/vm0/issues/33879)) ([bb81a9c](https://github.com/vm0-ai/vm0/commit/bb81a9ccd884e0dc907bc06c00983c07e7bea95e))

## [0.3.1](https://github.com/vm0-ai/vm0/compare/runner-rpc-client-v0.3.0...runner-rpc-client-v0.3.1) (2026-09-09)

## [0.3.0](https://github.com/vm0-ai/vm0/compare/runner-rpc-client-v0.2.1...runner-rpc-client-v0.3.0) (2026-09-08)


### Features

* **runner:** add bounded host-owned ssh execution ([#32526](https://github.com/vm0-ai/vm0/issues/32526)) ([7c84eb2](https://github.com/vm0-ai/vm0/commit/7c84eb254233ad62f4482f7213e1b297cc7e8692))

## [0.2.1](https://github.com/vm0-ai/vm0/compare/runner-rpc-client-v0.2.0...runner-rpc-client-v0.2.1) (2026-09-07)


### Refactoring

* **rust:** align workspace crate names with responsibilities ([#32307](https://github.com/vm0-ai/vm0/issues/32307)) ([39d81ce](https://github.com/vm0-ai/vm0/commit/39d81cedeb3c324ea48c3190e47ffb6c63bb28d9))

## [0.2.0](https://github.com/vm0-ai/vm0/compare/guest-rpc-v0.1.0...guest-rpc-v0.2.0) (2026-09-07)


### Features

* **rpc:** add generic guest-to-runner transport and sandbox fencing ([#32161](https://github.com/vm0-ai/vm0/issues/32161)) ([847d733](https://github.com/vm0-ai/vm0/commit/847d733315462a73b0aae20f992737b9df289bf9))
