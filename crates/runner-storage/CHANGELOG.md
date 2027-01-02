# Changelog

## [0.19.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.20...runner-storage-v0.19.0) (2027-01-02)


### Features

* resume grok sessions across home reuse and cold restore ([#62292](https://github.com/okou-ai/okou/issues/62292)) ([3140c57](https://github.com/okou-ai/okou/commit/3140c572ca758f717c7f909119a7d6bff8d0c15f))

## [0.18.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.19...runner-storage-v0.18.20) (2027-01-02)

## [0.18.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.18...runner-storage-v0.18.19) (2027-01-02)

## [0.18.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.17...runner-storage-v0.18.18) (2027-01-01)

## [0.18.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.16...runner-storage-v0.18.17) (2026-12-31)

## [0.18.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.15...runner-storage-v0.18.16) (2026-12-31)

## [0.18.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.14...runner-storage-v0.18.15) (2026-12-31)


### Bug Fixes

* **runner:** preserve claude code turns across session backup pruning ([#61511](https://github.com/okou-ai/okou/issues/61511)) ([30c8436](https://github.com/okou-ai/okou/commit/30c843685177903b4dde70cdbea8da4c6f4dbc99))

## [0.18.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.13...runner-storage-v0.18.14) (2026-12-30)


### Performance Improvements

* **runner:** stop read-only lock churn, retire locks on eviction, and batch gc scans ([#61484](https://github.com/okou-ai/okou/issues/61484)) ([79f7120](https://github.com/okou-ai/okou/commit/79f712034a2483418e368d6965c2b62e5ba759ce))

## [0.18.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.12...runner-storage-v0.18.13) (2026-12-30)

## [0.18.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.11...runner-storage-v0.18.12) (2026-12-29)

## [0.18.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.10...runner-storage-v0.18.11) (2026-12-29)


### Bug Fixes

* **runner:** skip repeated staging of unchanged invalid session files ([#60879](https://github.com/okou-ai/okou/issues/60879)) ([1f1b229](https://github.com/okou-ai/okou/commit/1f1b22997ee630d124970bc43e62d93592fb2880))

## [0.18.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.9...runner-storage-v0.18.10) (2026-12-28)


### Bug Fixes

* **runner:** preserve home handoffs and distinguish session backup failures ([#60486](https://github.com/okou-ai/okou/issues/60486)) ([0be1d78](https://github.com/okou-ai/okou/commit/0be1d7871fed80b2acc6614ad6fb8f8c8acb45f9))

## [0.18.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.8...runner-storage-v0.18.9) (2026-12-28)

## [0.18.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.7...runner-storage-v0.18.8) (2026-12-25)

## [0.18.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.6...runner-storage-v0.18.7) (2026-12-24)

## [0.18.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.5...runner-storage-v0.18.6) (2026-12-24)

## [0.18.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.4...runner-storage-v0.18.5) (2026-12-23)

## [0.18.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.3...runner-storage-v0.18.4) (2026-12-23)

## [0.18.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.2...runner-storage-v0.18.3) (2026-12-23)

## [0.18.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.1...runner-storage-v0.18.2) (2026-12-22)

## [0.18.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.18.0...runner-storage-v0.18.1) (2026-12-22)

## [0.18.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.17.2...runner-storage-v0.18.0) (2026-12-22)


### Features

* **runner:** stage sessions on home eviction and upload asynchronously ([#58075](https://github.com/okou-ai/okou/issues/58075)) ([85d4f8e](https://github.com/okou-ai/okou/commit/85d4f8e115b47114932850e4ea211bda32da9349))

## [0.17.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.17.1...runner-storage-v0.17.2) (2026-12-21)

## [0.17.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.17.0...runner-storage-v0.17.1) (2026-12-21)

## [0.17.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.16.0...runner-storage-v0.17.0) (2026-12-20)


### Features

* **runner:** restore the previous session in a fresh guest after local reuse misses ([#57998](https://github.com/okou-ai/okou/issues/57998)) ([cfa43e5](https://github.com/okou-ai/okou/commit/cfa43e5f8e08c591248425673d04e647f5532181))

## [0.16.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.15.0...runner-storage-v0.16.0) (2026-12-20)


### Features

* **runner:** prune oversized sessions during offline backup export ([#57964](https://github.com/okou-ai/okou/issues/57964)) ([dcd1c6c](https://github.com/okou-ai/okou/commit/dcd1c6c078b718d8415725df492917064f967b5b))

## [0.15.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.14.1...runner-storage-v0.15.0) (2026-12-20)


### Features

* **runner:** bound uncompressed session backup size limit ([#57946](https://github.com/okou-ai/okou/issues/57946)) ([e776eca](https://github.com/okou-ai/okou/commit/e776eca53321c7e3ed8d25bc88906929bbb37845))

## [0.14.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.14.0...runner-storage-v0.14.1) (2026-12-20)

## [0.14.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.55...runner-storage-v0.14.0) (2026-12-20)


### Features

* **runner:** export versionless session archives offline ([#57587](https://github.com/okou-ai/okou/issues/57587)) ([28b5eda](https://github.com/okou-ai/okou/commit/28b5eda30ccf064ef786a1361112a228fdc4ed0c))

## [0.13.55](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.54...runner-storage-v0.13.55) (2026-12-20)


### Refactoring

* **runner:** retire startup template mounts ([#57875](https://github.com/okou-ai/okou/issues/57875)) ([af97cf4](https://github.com/okou-ai/okou/commit/af97cf49bb11b021e84d9dda68a16e32c9c92a76))

## [0.13.54](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.53...runner-storage-v0.13.54) (2026-12-19)

## [0.13.53](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.52...runner-storage-v0.13.53) (2026-12-19)


### Performance Improvements

* **runner:** deliver guest and runner telemetry directly to axiom ([#57792](https://github.com/okou-ai/okou/issues/57792)) ([5716c0c](https://github.com/okou-ai/okou/commit/5716c0c47eeeb119f6572c2333a6e5fb75fc9409))

## [0.13.52](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.51...runner-storage-v0.13.52) (2026-12-18)

## [0.13.51](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.50...runner-storage-v0.13.51) (2026-12-18)

## [0.13.50](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.49...runner-storage-v0.13.50) (2026-12-17)

## [0.13.49](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.48...runner-storage-v0.13.49) (2026-12-17)


### Performance Improvements

* **runner:** batch storage-cache background-fill telemetry reports ([#57318](https://github.com/okou-ai/okou/issues/57318)) ([94b4ca4](https://github.com/okou-ai/okou/commit/94b4ca4639b74142d84a7853cec8ec471333c2a8))

## [0.13.48](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.47...runner-storage-v0.13.48) (2026-12-17)

## [0.13.47](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.46...runner-storage-v0.13.47) (2026-12-16)

## [0.13.46](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.45...runner-storage-v0.13.46) (2026-12-16)

## [0.13.45](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.44...runner-storage-v0.13.45) (2026-12-16)

## [0.13.44](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.43...runner-storage-v0.13.44) (2026-12-16)

## [0.13.43](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.42...runner-storage-v0.13.43) (2026-12-16)


### Performance Improvements

* **runner-storage:** optimize foreground decoded cache batch lookup ([#56886](https://github.com/okou-ai/okou/issues/56886)) ([74b71b7](https://github.com/okou-ai/okou/commit/74b71b75926a964b9846e81ca47c099e8db838e3))

## [0.13.42](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.41...runner-storage-v0.13.42) (2026-12-16)

## [0.13.41](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.40...runner-storage-v0.13.41) (2026-12-15)

## [0.13.40](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.39...runner-storage-v0.13.40) (2026-12-15)


### Bug Fixes

* **runner:** parse archive retry-after dates using http rules ([#56717](https://github.com/okou-ai/okou/issues/56717)) ([f322676](https://github.com/okou-ai/okou/commit/f3226760457dfaea929cc0959ca7017c2890672b))
* **runner:** restore and validate all gzip members in storage archives ([#56729](https://github.com/okou-ai/okou/issues/56729)) ([1f1e0d1](https://github.com/okou-ai/okou/commit/1f1e0d1994bed8145efa5d9549de68b6a76e3ff8))

## [0.13.39](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.38...runner-storage-v0.13.39) (2026-12-15)

## [0.13.38](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.37...runner-storage-v0.13.38) (2026-12-15)

## [0.13.37](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.36...runner-storage-v0.13.37) (2026-12-15)

## [0.13.36](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.35...runner-storage-v0.13.36) (2026-12-14)

## [0.13.35](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.34...runner-storage-v0.13.35) (2026-12-14)

## [0.13.34](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.33...runner-storage-v0.13.34) (2026-12-14)


### Performance Improvements

* **runner:** execute disjoint storage batches concurrently in guest ([#56139](https://github.com/okou-ai/okou/issues/56139)) ([783baac](https://github.com/okou-ai/okou/commit/783baac1eae2e05f0c332500afde8ebb9af819dd))

## [0.13.33](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.32...runner-storage-v0.13.33) (2026-12-13)


### Bug Fixes

* **runner-storage:** probe cached archive under shared lock before background fill ([#56131](https://github.com/okou-ai/okou/issues/56131)) ([b3b0a25](https://github.com/okou-ai/okou/commit/b3b0a252d244787f56ef876b6de718192e60fb13))

## [0.13.32](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.31...runner-storage-v0.13.32) (2026-12-13)

## [0.13.31](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.30...runner-storage-v0.13.31) (2026-12-13)

## [0.13.30](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.29...runner-storage-v0.13.30) (2026-12-13)

## [0.13.29](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.28...runner-storage-v0.13.29) (2026-12-13)

## [0.13.28](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.27...runner-storage-v0.13.28) (2026-12-13)

## [0.13.27](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.26...runner-storage-v0.13.27) (2026-12-12)

## [0.13.26](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.25...runner-storage-v0.13.26) (2026-12-11)

## [0.13.25](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.24...runner-storage-v0.13.25) (2026-12-11)

## [0.13.24](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.23...runner-storage-v0.13.24) (2026-12-11)

## [0.13.23](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.22...runner-storage-v0.13.23) (2026-12-11)


### Performance Improvements

* **runner:** pipeline large ordered storage pairs ([#55629](https://github.com/okou-ai/okou/issues/55629)) ([1ffe687](https://github.com/okou-ai/okou/commit/1ffe687ad6589191a20ecd1a02330b59e77badbb))

## [0.13.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.21...runner-storage-v0.13.22) (2026-12-11)

## [0.13.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.20...runner-storage-v0.13.21) (2026-12-11)

## [0.13.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.19...runner-storage-v0.13.20) (2026-12-10)

## [0.13.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.18...runner-storage-v0.13.19) (2026-12-10)

## [0.13.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.17...runner-storage-v0.13.18) (2026-12-10)

## [0.13.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.16...runner-storage-v0.13.17) (2026-12-09)


### Performance Improvements

* **runner:** eliminate host payload copies in guest storage apply via vectored framing ([#55338](https://github.com/okou-ai/okou/issues/55338)) ([525132c](https://github.com/okou-ai/okou/commit/525132c86d3d60615af68fea8dab2ffe53780e20))

## [0.13.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.15...runner-storage-v0.13.16) (2026-12-09)

## [0.13.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.14...runner-storage-v0.13.15) (2026-12-09)


### Performance Improvements

* **runner:** avoid ordinary-read starvation under small fresh delivery ([#55302](https://github.com/okou-ai/okou/issues/55302)) ([5ae870b](https://github.com/okou-ai/okou/commit/5ae870b39875aee018120c522558c5576b5c0707))

## [0.13.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.13...runner-storage-v0.13.14) (2026-12-09)

## [0.13.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.12...runner-storage-v0.13.13) (2026-12-09)

## [0.13.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.11...runner-storage-v0.13.12) (2026-12-08)

## [0.13.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.10...runner-storage-v0.13.11) (2026-12-08)

## [0.13.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.9...runner-storage-v0.13.10) (2026-12-08)


### Bug Fixes

* **runner:** retain warm archives after deferred preparation ([#54987](https://github.com/okou-ai/okou/issues/54987)) ([ab3efe7](https://github.com/okou-ai/okou/commit/ab3efe70bbbd56a16ec48a96dda97b224c9f11ea))

## [0.13.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.8...runner-storage-v0.13.9) (2026-12-07)

## [0.13.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.7...runner-storage-v0.13.8) (2026-12-07)

## [0.13.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.6...runner-storage-v0.13.7) (2026-12-07)


### Performance Improvements

* **runner:** warm decoded cache during committed memory background fill ([#54825](https://github.com/okou-ai/okou/issues/54825)) ([c447c60](https://github.com/okou-ai/okou/commit/c447c60cee1d64a408ce70357068b94c55557feb))

## [0.13.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.5...runner-storage-v0.13.6) (2026-12-07)

## [0.13.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.4...runner-storage-v0.13.5) (2026-12-07)

## [0.13.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.3...runner-storage-v0.13.4) (2026-12-07)

## [0.13.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.2...runner-storage-v0.13.3) (2026-12-07)

## [0.13.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.1...runner-storage-v0.13.2) (2026-12-06)


### Performance Improvements

* **runner:** inline bounded fresh storage archives across eligible starts ([#54642](https://github.com/okou-ai/okou/issues/54642)) ([5d6667e](https://github.com/okou-ai/okou/commit/5d6667e0322fd262a5fe4893046be287fc053a38))

## [0.13.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.13.0...runner-storage-v0.13.1) (2026-12-06)

## [0.13.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.75...runner-storage-v0.13.0) (2026-12-06)


### Features

* report actual runner storage mounts in activity debug ([#54587](https://github.com/okou-ai/okou/issues/54587)) ([5298676](https://github.com/okou-ai/okou/commit/5298676a8619c4d502dc8af50aba2bb3ac65704b))

## [0.12.75](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.74...runner-storage-v0.12.75) (2026-12-06)


### Performance Improvements

* **runner:** inline warm storage archives across home, sandbox, and multi-batch starts ([#54430](https://github.com/okou-ai/okou/issues/54430)) ([0f35bc4](https://github.com/okou-ai/okou/commit/0f35bc4932c3230ced2e39e95b22445e8a16bb93))

## [0.12.74](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.73...runner-storage-v0.12.74) (2026-12-05)

## [0.12.73](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.72...runner-storage-v0.12.73) (2026-12-04)

## [0.12.72](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.71...runner-storage-v0.12.72) (2026-12-04)

## [0.12.71](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.70...runner-storage-v0.12.71) (2026-12-04)


### Performance Improvements

* **runner:** avoid staging archives in a single mixed storage apply ([#53404](https://github.com/okou-ai/okou/issues/53404)) ([db9eb7c](https://github.com/okou-ai/okou/commit/db9eb7c45276aa6a98d777d8fc2bbb95bbc1f18a))

## [0.12.70](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.69...runner-storage-v0.12.70) (2026-12-04)

## [0.12.69](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.68...runner-storage-v0.12.69) (2026-12-03)

## [0.12.68](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.67...runner-storage-v0.12.68) (2026-12-03)

## [0.12.67](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.66...runner-storage-v0.12.67) (2026-12-03)


### Performance Improvements

* **runner-storage:** read cached archives in one blocking task ([#53147](https://github.com/okou-ai/okou/issues/53147)) ([7094411](https://github.com/okou-ai/okou/commit/7094411d75e0a21801b6cc37fbbd87383a629e9b))

## [0.12.66](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.65...runner-storage-v0.12.66) (2026-12-03)

## [0.12.65](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.64...runner-storage-v0.12.65) (2026-12-03)


### Performance Improvements

* **runner:** inline isolated artifact replacements on reused home ([#53100](https://github.com/okou-ai/okou/issues/53100)) ([3713611](https://github.com/okou-ai/okou/commit/3713611d3d0a56f7928c1e9858bd9ee514d09648))

## [0.12.64](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.63...runner-storage-v0.12.64) (2026-12-02)

## [0.12.63](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.62...runner-storage-v0.12.63) (2026-12-02)

## [0.12.62](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.61...runner-storage-v0.12.62) (2026-12-02)


### Performance Improvements

* **storage:** apply ready batches in one guest call ([#52861](https://github.com/okou-ai/okou/issues/52861)) ([dee7d29](https://github.com/okou-ai/okou/commit/dee7d2932971c355ad59354e21d83f15ff60a197))

## [0.12.61](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.60...runner-storage-v0.12.61) (2026-12-02)

## [0.12.60](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.59...runner-storage-v0.12.60) (2026-12-02)

## [0.12.59](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.58...runner-storage-v0.12.59) (2026-12-02)

## [0.12.58](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.57...runner-storage-v0.12.58) (2026-12-01)


### Documentation

* **runner-storage:** clarify the compressed r2 template size limit ([#52417](https://github.com/okou-ai/okou/issues/52417)) ([eaffbc3](https://github.com/okou-ai/okou/commit/eaffbc3ca5ad4649c69cbf91104cac3bd7ad64f2))
* **rust:** correct the r2 multipart upload buffer estimate ([#52419](https://github.com/okou-ai/okou/issues/52419)) ([d8910c8](https://github.com/okou-ai/okou/commit/d8910c89611eb4e49a33a60a685c4ffca00fb164))

## [0.12.57](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.56...runner-storage-v0.12.57) (2026-12-01)

## [0.12.56](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.55...runner-storage-v0.12.56) (2026-12-01)

## [0.12.55](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.54...runner-storage-v0.12.55) (2026-12-01)


### Performance Improvements

* **runner:** overlap exact sandbox restore with storage selection ([#52341](https://github.com/okou-ai/okou/issues/52341)) ([39dc1dd](https://github.com/okou-ai/okou/commit/39dc1ddc60f4bf87d505e8f3d74cf1e06baa839d))

## [0.12.54](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.53...runner-storage-v0.12.54) (2026-12-01)


### Refactoring

* **storage:** remove legacy home instruction cleanup ([#52322](https://github.com/okou-ai/okou/issues/52322)) ([5080f8f](https://github.com/okou-ai/okou/commit/5080f8f56817954b81d3bad3a5615c3dae186b88))

## [0.12.53](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.52...runner-storage-v0.12.53) (2026-12-01)


### Refactoring

* **storage:** remove duplicate fresh delivery telemetry ([#52301](https://github.com/okou-ai/okou/issues/52301)) ([a59f781](https://github.com/okou-ai/okou/commit/a59f781a2ab881a838a77be3d7dd85de27ff2d0f))

## [0.12.52](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.51...runner-storage-v0.12.52) (2026-12-01)


### Refactoring

* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))

## [0.12.51](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.50...runner-storage-v0.12.51) (2026-12-01)


### Performance Improvements

* **runner:** skip redundant apply for reused empty memory ([#52230](https://github.com/okou-ai/okou/issues/52230)) ([acfe576](https://github.com/okou-ai/okou/commit/acfe576c932ab382bae23110ca318daa5cb52d07))

## [0.12.50](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.49...runner-storage-v0.12.50) (2026-12-01)


### Performance Improvements

* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))

## [0.12.49](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.48...runner-storage-v0.12.49) (2026-11-30)

## [0.12.48](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.47...runner-storage-v0.12.48) (2026-11-30)

## [0.12.47](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.46...runner-storage-v0.12.47) (2026-11-30)


### Performance Improvements

* **runner:** inline warm archives on cold startup ([#52008](https://github.com/okou-ai/okou/issues/52008)) ([9c515c6](https://github.com/okou-ai/okou/commit/9c515c6bb8203339bee53f04903e3851dd12a943))

## [0.12.46](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.45...runner-storage-v0.12.46) (2026-11-30)

## [0.12.45](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.44...runner-storage-v0.12.45) (2026-11-30)

## [0.12.44](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.43...runner-storage-v0.12.44) (2026-11-29)


### Refactoring

* **runner-storage:** share guest staging batch ownership ([#51910](https://github.com/okou-ai/okou/issues/51910)) ([2005e36](https://github.com/okou-ai/okou/commit/2005e364b4a2ba14b5bdfa71613366596d7cd7cb))

## [0.12.43](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.42...runner-storage-v0.12.43) (2026-11-28)

## [0.12.42](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.41...runner-storage-v0.12.42) (2026-11-28)

## [0.12.41](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.40...runner-storage-v0.12.41) (2026-11-28)

## [0.12.40](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.39...runner-storage-v0.12.40) (2026-11-28)

## [0.12.39](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.38...runner-storage-v0.12.39) (2026-11-28)

## [0.12.38](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.37...runner-storage-v0.12.38) (2026-11-27)


### Refactoring

* **runner:** retire preserved download checks for instructions ([#51570](https://github.com/okou-ai/okou/issues/51570)) ([8e032d2](https://github.com/okou-ai/okou/commit/8e032d2f6c483b9e12eab92fa68004b42af9f9e3))


### Performance Improvements

* **runner-storage:** inline warm archives during mixed storage apply ([#51600](https://github.com/okou-ai/okou/issues/51600)) ([bdb05ea](https://github.com/okou-ai/okou/commit/bdb05eaedd853330ed18649d06ea545e53700cba))

## [0.12.37](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.36...runner-storage-v0.12.37) (2026-11-27)

## [0.12.36](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.35...runner-storage-v0.12.36) (2026-11-27)


### Performance Improvements

* **runner:** reuse memory during the instructions check ([#51513](https://github.com/okou-ai/okou/issues/51513)) ([63edb54](https://github.com/okou-ai/okou/commit/63edb54e292ddc275688ac78ee7fb5158e563fa1))

## [0.12.35](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.34...runner-storage-v0.12.35) (2026-11-27)

## [0.12.34](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.33...runner-storage-v0.12.34) (2026-11-27)

## [0.12.33](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.32...runner-storage-v0.12.33) (2026-11-27)


### Performance Improvements

* **runner-storage:** inline small fresh artifacts on blank startup ([#51388](https://github.com/okou-ai/okou/issues/51388)) ([14bb67e](https://github.com/okou-ai/okou/commit/14bb67e2e1267daf8ec0cd511adfb77c8415970c))

## [0.12.32](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.31...runner-storage-v0.12.32) (2026-11-27)

## [0.12.31](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.30...runner-storage-v0.12.31) (2026-11-27)

## [0.12.30](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.29...runner-storage-v0.12.30) (2026-11-27)

## [0.12.29](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.28...runner-storage-v0.12.29) (2026-11-27)

## [0.12.28](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.27...runner-storage-v0.12.28) (2026-11-26)


### Performance Improvements

* **runner:** inline warm artifact archives on blank startup ([#51172](https://github.com/okou-ai/okou/issues/51172)) ([65d01d2](https://github.com/okou-ai/okou/commit/65d01d216eeba83e5ea7687eb60c9ec5681f8ef5))

## [0.12.27](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.26...runner-storage-v0.12.27) (2026-11-26)

## [0.12.26](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.25...runner-storage-v0.12.26) (2026-11-26)

## [0.12.25](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.24...runner-storage-v0.12.25) (2026-11-26)

## [0.12.24](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.23...runner-storage-v0.12.24) (2026-11-25)

## [0.12.23](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.22...runner-storage-v0.12.23) (2026-11-24)


### Performance Improvements

* **runner-storage:** bound the first fresh archive connection ([#50640](https://github.com/okou-ai/okou/issues/50640)) ([6a15838](https://github.com/okou-ai/okou/commit/6a15838679de4ac560ebda8703e7ef890d5e8972))

## [0.12.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.21...runner-storage-v0.12.22) (2026-11-24)

## [0.12.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.20...runner-storage-v0.12.21) (2026-11-24)

## [0.12.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.19...runner-storage-v0.12.20) (2026-11-24)

## [0.12.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.18...runner-storage-v0.12.19) (2026-11-24)

## [0.12.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.17...runner-storage-v0.12.18) (2026-11-24)

## [0.12.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.16...runner-storage-v0.12.17) (2026-11-24)

## [0.12.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.15...runner-storage-v0.12.16) (2026-11-23)


### Refactoring

* **runner-storage:** share guest staging batch writes ([#50324](https://github.com/okou-ai/okou/issues/50324)) ([6f559bc](https://github.com/okou-ai/okou/commit/6f559bcd48c29ca08a95cf82e7323cbfbb8b6157))

## [0.12.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.14...runner-storage-v0.12.15) (2026-11-23)

## [0.12.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.13...runner-storage-v0.12.14) (2026-11-23)


### Performance Improvements

* **runner-storage:** overlap warm cache staging with slow fresh delivery ([#50143](https://github.com/okou-ai/okou/issues/50143)) ([a569b71](https://github.com/okou-ai/okou/commit/a569b71a2bbc79d7b1bd4b9babfb298b3bd143bb))

## [0.12.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.12...runner-storage-v0.12.13) (2026-11-23)


### Performance Improvements

* **runner:** prewarm committed memory archives ([#50072](https://github.com/okou-ai/okou/issues/50072)) ([9c7ce5a](https://github.com/okou-ai/okou/commit/9c7ce5ab35704edc606231b1976ab826fa8e4df3))

## [0.12.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.11...runner-storage-v0.12.12) (2026-11-22)


### Refactoring

* migrate run telemetry and runner callbacks ([#50027](https://github.com/okou-ai/okou/issues/50027)) ([08dc352](https://github.com/okou-ai/okou/commit/08dc352da3fda206528eaddfef6bb60efcf68db6))

## [0.12.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.10...runner-storage-v0.12.11) (2026-11-22)

## [0.12.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.9...runner-storage-v0.12.10) (2026-11-21)


### Performance Improvements

* **runner-storage:** combine archive presence and shared lock probes ([#49723](https://github.com/okou-ai/okou/issues/49723)) ([669e883](https://github.com/okou-ai/okou/commit/669e883a2b415ba5bb3b5f545015575edd1e2fb5))

## [0.12.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.8...runner-storage-v0.12.9) (2026-11-21)


### Performance Improvements

* **runner-storage:** read cache metadata and archive in one task ([#49717](https://github.com/okou-ai/okou/issues/49717)) ([1e32cda](https://github.com/okou-ai/okou/commit/1e32cdabce639aa768735c1fc05fdaa4f8f519d1))
* **runner-storage:** read cached archives in one blocking task ([#49695](https://github.com/okou-ai/okou/issues/49695)) ([2770366](https://github.com/okou-ai/okou/commit/2770366377cd2c78d7deeb47d66dcbc3a678e2ad))

## [0.12.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.7...runner-storage-v0.12.8) (2026-11-21)


### Performance Improvements

* **runner-storage:** avoid allocating decoded cache digest strings ([#49673](https://github.com/okou-ai/okou/issues/49673)) ([1491c15](https://github.com/okou-ai/okou/commit/1491c158ccdb9bf61999b78899dc81b267f9fdfa))

## [0.12.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.6...runner-storage-v0.12.7) (2026-11-21)


### Performance Improvements

* **runner-storage:** reuse the open decoded cache entry for age refresh ([#49623](https://github.com/okou-ai/okou/issues/49623)) ([444c73e](https://github.com/okou-ai/okou/commit/444c73ebc56a2ba87ef6782251958c5c1b769696))

## [0.12.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.5...runner-storage-v0.12.6) (2026-11-20)


### Refactoring

* **runner:** retire optional execution package handling ([#49568](https://github.com/okou-ai/okou/issues/49568)) ([3ec3a12](https://github.com/okou-ai/okou/commit/3ec3a12f234394a2594d07852747fe45f1c08433))

## [0.12.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.4...runner-storage-v0.12.5) (2026-11-20)


### Bug Fixes

* **runner:** isolate optional package mount failures ([#49375](https://github.com/okou-ai/okou/issues/49375)) ([56468e0](https://github.com/okou-ai/okou/commit/56468e04dfb10c1adce08e41698106db41ec6bf3))

## [0.12.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.3...runner-storage-v0.12.4) (2026-11-20)


### Performance Improvements

* **runner-storage:** reuse lock directory validation during decoded lookup ([#49507](https://github.com/okou-ai/okou/issues/49507)) ([7bce2d6](https://github.com/okou-ai/okou/commit/7bce2d6ad365e3f9f37954859e09edbd0ef9c122))

## [0.12.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.2...runner-storage-v0.12.3) (2026-11-20)

## [0.12.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.1...runner-storage-v0.12.2) (2026-11-20)


### Performance Improvements

* **runner-storage:** overlap saturated archive delivery ([#49427](https://github.com/okou-ai/okou/issues/49427)) ([a8b60c6](https://github.com/okou-ai/okou/commit/a8b60c6771f9704c207d51aa56dd27a43a727705))

## [0.12.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.12.0...runner-storage-v0.12.1) (2026-11-20)

## [0.12.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.11...runner-storage-v0.12.0) (2026-11-20)


### Features

* **runner:** accept optionality on execution Skill bundles ([#49266](https://github.com/okou-ai/okou/issues/49266)) ([64bd508](https://github.com/okou-ai/okou/commit/64bd508da7156eac1672d135fdca8fe9437501ec))

## [0.11.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.10...runner-storage-v0.11.11) (2026-11-19)

## [0.11.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.9...runner-storage-v0.11.10) (2026-11-19)

## [0.11.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.8...runner-storage-v0.11.9) (2026-11-19)

## [0.11.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.7...runner-storage-v0.11.8) (2026-11-19)


### Refactoring

* **runner-storage:** share storage cache count labels ([#48963](https://github.com/okou-ai/okou/issues/48963)) ([4d6b26b](https://github.com/okou-ai/okou/commit/4d6b26bbd87df2beebe4edb59280c394f4c7ec0b))

## [0.11.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.6...runner-storage-v0.11.7) (2026-11-19)

## [0.11.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.5...runner-storage-v0.11.6) (2026-11-19)

## [0.11.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.4...runner-storage-v0.11.5) (2026-11-19)


### Performance Improvements

* **runner:** retain more archive fills after slow downloads ([#48770](https://github.com/okou-ai/okou/issues/48770)) ([d19e0c2](https://github.com/okou-ai/okou/commit/d19e0c2107fe26c14d4c05f423f5327cfb33dab9))

## [0.11.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.3...runner-storage-v0.11.4) (2026-11-18)

## [0.11.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.2...runner-storage-v0.11.3) (2026-11-18)

## [0.11.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.1...runner-storage-v0.11.2) (2026-11-18)

## [0.11.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.11.0...runner-storage-v0.11.1) (2026-11-18)

## [0.11.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.43...runner-storage-v0.11.0) (2026-11-18)


### Features

* **runner:** attribute home lifecycle and entry-lock latency ([#48623](https://github.com/okou-ai/okou/issues/48623)) ([4ddc9c7](https://github.com/okou-ai/okou/commit/4ddc9c76a7d6d9e4d0b0055d5c84cfe6c562f593))

## [0.10.43](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.42...runner-storage-v0.10.43) (2026-11-18)

## [0.10.42](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.41...runner-storage-v0.10.42) (2026-11-18)

## [0.10.41](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.40...runner-storage-v0.10.41) (2026-11-18)

## [0.10.40](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.39...runner-storage-v0.10.40) (2026-11-18)

## [0.10.39](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.38...runner-storage-v0.10.39) (2026-11-17)

## [0.10.38](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.37...runner-storage-v0.10.38) (2026-11-17)


### Performance Improvements

* **runner:** attribute archive staging writes ([#48338](https://github.com/okou-ai/okou/issues/48338)) ([1aeffbc](https://github.com/okou-ai/okou/commit/1aeffbc8c757415acb407157dba177305ed1b210))

## [0.10.37](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.36...runner-storage-v0.10.37) (2026-11-17)

## [0.10.36](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.35...runner-storage-v0.10.36) (2026-11-17)

## [0.10.35](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.34...runner-storage-v0.10.35) (2026-11-17)

## [0.10.34](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.33...runner-storage-v0.10.34) (2026-11-17)

## [0.10.33](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.32...runner-storage-v0.10.33) (2026-11-17)

## [0.10.32](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.31...runner-storage-v0.10.32) (2026-11-17)

## [0.10.31](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.30...runner-storage-v0.10.31) (2026-11-16)

## [0.10.30](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.29...runner-storage-v0.10.30) (2026-11-16)

## [0.10.29](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.28...runner-storage-v0.10.29) (2026-11-16)

## [0.10.28](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.27...runner-storage-v0.10.28) (2026-11-16)

## [0.10.27](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.26...runner-storage-v0.10.27) (2026-11-16)

## [0.10.26](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.25...runner-storage-v0.10.26) (2026-11-16)

## [0.10.25](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.24...runner-storage-v0.10.25) (2026-11-15)

## [0.10.24](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.23...runner-storage-v0.10.24) (2026-11-14)

## [0.10.23](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.22...runner-storage-v0.10.23) (2026-11-14)

## [0.10.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.21...runner-storage-v0.10.22) (2026-11-14)

## [0.10.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.20...runner-storage-v0.10.21) (2026-11-14)

## [0.10.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.19...runner-storage-v0.10.20) (2026-11-13)

## [0.10.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.18...runner-storage-v0.10.19) (2026-11-13)

## [0.10.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.17...runner-storage-v0.10.18) (2026-11-13)

## [0.10.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.16...runner-storage-v0.10.17) (2026-11-13)

## [0.10.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.15...runner-storage-v0.10.16) (2026-11-12)

## [0.10.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.14...runner-storage-v0.10.15) (2026-11-12)

## [0.10.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.13...runner-storage-v0.10.14) (2026-11-12)

## [0.10.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.12...runner-storage-v0.10.13) (2026-11-11)


### Bug Fixes

* **runner-storage:** retain flock through missing-cache cleanup ([#46591](https://github.com/okou-ai/okou/issues/46591)) ([82fe2d2](https://github.com/okou-ai/okou/commit/82fe2d28e3fde16d581f0d70aab878b0b9237eb4))

## [0.10.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.11...runner-storage-v0.10.12) (2026-11-11)

## [0.10.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.10...runner-storage-v0.10.11) (2026-11-11)


### Performance Improvements

* **runner:** stage archives during active guest application ([#46517](https://github.com/okou-ai/okou/issues/46517)) ([f236d85](https://github.com/okou-ai/okou/commit/f236d8567fbd20bcba7be1c68aa2dd3bfd06009f))

## [0.10.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.9...runner-storage-v0.10.10) (2026-11-11)


### Bug Fixes

* **storage:** scope decoded rejections to admission policy ([#46497](https://github.com/okou-ai/okou/issues/46497)) ([cff7060](https://github.com/okou-ai/okou/commit/cff7060231c11599897a23692a98b6fc7461d203))

## [0.10.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.8...runner-storage-v0.10.9) (2026-11-11)

## [0.10.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.7...runner-storage-v0.10.8) (2026-11-10)


### Performance Improvements

* **runner:** negotiate gzip for api json responses ([#46459](https://github.com/okou-ai/okou/issues/46459)) ([c02d10c](https://github.com/okou-ai/okou/commit/c02d10cd31ce971e6e6b50f6fab80aa03af140a9))

## [0.10.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.6...runner-storage-v0.10.7) (2026-11-10)


### Performance Improvements

* **runner:** overlap split storage application with source preparation ([#46416](https://github.com/okou-ai/okou/issues/46416)) ([753d1b5](https://github.com/okou-ai/okou/commit/753d1b55b6b937b554f20673bc4bb97fd09541b9))

## [0.10.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.5...runner-storage-v0.10.6) (2026-11-10)


### Refactoring

* **runner-storage:** isolate background fill lifecycle ([#46283](https://github.com/okou-ai/okou/issues/46283)) ([ca9865a](https://github.com/okou-ai/okou/commit/ca9865a050a9b6f9858e0fe5147389c36c10e6e6))

## [0.10.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.4...runner-storage-v0.10.5) (2026-11-10)

## [0.10.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.3...runner-storage-v0.10.4) (2026-11-09)

## [0.10.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.2...runner-storage-v0.10.3) (2026-11-09)

## [0.10.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.1...runner-storage-v0.10.2) (2026-11-09)

## [0.10.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.10.0...runner-storage-v0.10.1) (2026-11-09)

## [0.10.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.9.2...runner-storage-v0.10.0) (2026-11-08)


### Features

* prepare template guidance bundle readers ([#45935](https://github.com/okou-ai/okou/issues/45935)) ([f7dce82](https://github.com/okou-ai/okou/commit/f7dce82c3f8feef4c1b1269552c69b839cfcf9c6))

## [0.9.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.9.1...runner-storage-v0.9.2) (2026-11-07)


### Performance Improvements

* **runner:** overlap ready storage with cold archive delivery ([#45841](https://github.com/okou-ai/okou/issues/45841)) ([109d67a](https://github.com/okou-ai/okou/commit/109d67a03b63a3e53938af322ae13a7dd6507a52))

## [0.9.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.9.0...runner-storage-v0.9.1) (2026-11-07)

## [0.9.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.39...runner-storage-v0.9.0) (2026-11-07)


### Features

* **guest-storage:** add event-driven pending archive readiness ([#45766](https://github.com/okou-ai/okou/issues/45766)) ([2fe135a](https://github.com/okou-ai/okou/commit/2fe135ae51a7a4a3624917b3a987b43ab142b9b5))

## [0.8.39](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.38...runner-storage-v0.8.39) (2026-11-06)

## [0.8.38](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.37...runner-storage-v0.8.38) (2026-11-06)

## [0.8.37](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.36...runner-storage-v0.8.37) (2026-11-06)

## [0.8.36](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.35...runner-storage-v0.8.36) (2026-11-06)

## [0.8.35](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.34...runner-storage-v0.8.35) (2026-11-06)


### Performance Improvements

* **runner:** overlap cached archive preparation with cold delivery ([#45657](https://github.com/okou-ai/okou/issues/45657)) ([b9c39f2](https://github.com/okou-ai/okou/commit/b9c39f26a6cd588e164164c75a79c462d9fc6128))

## [0.8.34](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.33...runner-storage-v0.8.34) (2026-11-06)

## [0.8.33](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.32...runner-storage-v0.8.33) (2026-11-06)


### Refactoring

* **test-support:** share r2 multipart success fixtures ([#45548](https://github.com/okou-ai/okou/issues/45548)) ([0a1e96e](https://github.com/okou-ai/okou/commit/0a1e96ef1a37e190a58e4cc1803c2086a163c240))

## [0.8.32](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.31...runner-storage-v0.8.32) (2026-11-05)

## [0.8.31](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.30...runner-storage-v0.8.31) (2026-11-05)

## [0.8.30](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.29...runner-storage-v0.8.30) (2026-11-05)

## [0.8.29](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.28...runner-storage-v0.8.29) (2026-11-05)

## [0.8.28](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.27...runner-storage-v0.8.28) (2026-11-05)

## [0.8.27](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.26...runner-storage-v0.8.27) (2026-11-04)

## [0.8.26](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.25...runner-storage-v0.8.26) (2026-11-04)

## [0.8.25](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.24...runner-storage-v0.8.25) (2026-11-04)


### Refactoring

* **test:** share the s3 partial-body error fixture ([#45118](https://github.com/okou-ai/okou/issues/45118)) ([413a9a3](https://github.com/okou-ai/okou/commit/413a9a3f1b856a77ffd86ddbe6a728913285a46f))

## [0.8.24](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.23...runner-storage-v0.8.24) (2026-11-04)


### Performance Improvements

* **runner:** bypass shell setup for fixed instruction preparation ([#45031](https://github.com/okou-ai/okou/issues/45031)) ([57a4b14](https://github.com/okou-ai/okou/commit/57a4b1496559234cd35b93565e135727c00202a9))

## [0.8.23](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.22...runner-storage-v0.8.23) (2026-11-03)

## [0.8.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.21...runner-storage-v0.8.22) (2026-11-03)

## [0.8.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.20...runner-storage-v0.8.21) (2026-11-03)

## [0.8.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.19...runner-storage-v0.8.20) (2026-11-03)

## [0.8.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.18...runner-storage-v0.8.19) (2026-11-03)


### Refactoring

* **runner:** reuse applied instructions and normalize claim storage ([#44702](https://github.com/okou-ai/okou/issues/44702)) ([0265020](https://github.com/okou-ai/okou/commit/0265020ba6235f07e0a03027826c336cceeee4eb))
* **rust:** type single-task abort ownership ([#44786](https://github.com/okou-ai/okou/issues/44786)) ([7883190](https://github.com/okou-ai/okou/commit/78831900d6af8fc1f0958b02e93052f8578c18bf))

## [0.8.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.17...runner-storage-v0.8.18) (2026-11-02)


### Refactoring

* **runner:** retire orphaned guest file compression transport ([#44713](https://github.com/okou-ai/okou/issues/44713)) ([5dc1d17](https://github.com/okou-ai/okou/commit/5dc1d17b797535c5e154a6cf5960534363966fe0))

## [0.8.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.16...runner-storage-v0.8.17) (2026-11-02)


### Refactoring

* **runner:** unify content bundle caching through storage planning ([#44595](https://github.com/okou-ai/okou/issues/44595)) ([71bb2b9](https://github.com/okou-ai/okou/commit/71bb2b9ff1b61f769497d6af79af182dbf510209))

## [0.8.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.15...runner-storage-v0.8.16) (2026-11-02)

## [0.8.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.14...runner-storage-v0.8.15) (2026-11-02)

## [0.8.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.13...runner-storage-v0.8.14) (2026-11-01)


### Refactoring

* **rust:** consolidate remaining test modules ([#44510](https://github.com/okou-ai/okou/issues/44510)) ([118202f](https://github.com/okou-ai/okou/commit/118202f39eea0d0872205d09a1ef19f90882fad9))

## [0.8.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.12...runner-storage-v0.8.13) (2026-11-01)

## [0.8.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.11...runner-storage-v0.8.12) (2026-11-01)

## [0.8.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.10...runner-storage-v0.8.11) (2026-10-31)

## [0.8.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.9...runner-storage-v0.8.10) (2026-10-31)

## [0.8.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.8...runner-storage-v0.8.9) (2026-10-31)

## [0.8.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.7...runner-storage-v0.8.8) (2026-10-31)


### Refactoring

* **runner:** retire legacy content delivery ([#44383](https://github.com/okou-ai/okou/issues/44383)) ([aa52387](https://github.com/okou-ai/okou/commit/aa52387e9a4e19abdae3d5ab7a7be54f6b10fafd))

## [0.8.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.6...runner-storage-v0.8.7) (2026-10-31)

## [0.8.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.5...runner-storage-v0.8.6) (2026-10-30)

## [0.8.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.4...runner-storage-v0.8.5) (2026-10-30)

## [0.8.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.3...runner-storage-v0.8.4) (2026-10-30)

## [0.8.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.2...runner-storage-v0.8.3) (2026-10-30)

## [0.8.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.1...runner-storage-v0.8.2) (2026-10-30)

## [0.8.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.8.0...runner-storage-v0.8.1) (2026-10-30)

## [0.8.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.7...runner-storage-v0.8.0) (2026-10-30)


### Features

* prepare content-addressed instruction and workflow bundles ([#44189](https://github.com/okou-ai/okou/issues/44189)) ([fc8f994](https://github.com/okou-ai/okou/commit/fc8f99468cc7946843620ff655ae22c09f9cb2ae))

## [0.7.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.6...runner-storage-v0.7.7) (2026-10-30)

## [0.7.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.5...runner-storage-v0.7.6) (2026-10-29)

## [0.7.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.4...runner-storage-v0.7.5) (2026-10-29)


### Performance Improvements

* prepare metadata-only workflow claims and downloads ([#43667](https://github.com/okou-ai/okou/issues/43667)) ([6fd2905](https://github.com/okou-ai/okou/commit/6fd29050029b5a521f75d0500e9876a11649afe6)) [#43642](https://github.com/okou-ai/okou/issues/43642)

## [0.7.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.3...runner-storage-v0.7.4) (2026-10-28)

## [0.7.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.2...runner-storage-v0.7.3) (2026-10-28)


### Bug Fixes

* **runner-storage:** retain cache locks through physical gc deletion ([#43557](https://github.com/okou-ai/okou/issues/43557)) ([9711081](https://github.com/okou-ai/okou/commit/971108115d0031bd3a228429d0d61e2650a5a88b))
* **runner:** retain service locks through physical version gc deletion ([#43571](https://github.com/okou-ai/okou/issues/43571)) ([16cc08b](https://github.com/okou-ai/okou/commit/16cc08b8c86cd8c20f1b6e65b601acfd7cc9cd4d))

## [0.7.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.1...runner-storage-v0.7.2) (2026-10-27)


### Bug Fixes

* **runner-host:** retain gc lock custody through physical removal ([#43541](https://github.com/okou-ai/okou/issues/43541)) ([1a38580](https://github.com/okou-ai/okou/commit/1a3858059ececb7582b6231763a386a85d9922a9))

## [0.7.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.7.0...runner-storage-v0.7.1) (2026-10-27)


### Performance Improvements

* **runner-storage:** retry stalled first archive headers sooner ([#43499](https://github.com/okou-ai/okou/issues/43499)) ([aeb7be6](https://github.com/okou-ai/okou/commit/aeb7be68c01a0277e70108ab87b11dc066ed7647))

## [0.7.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.17...runner-storage-v0.7.0) (2026-10-27)


### Features

* distribute custom workflows at claim time ([#43216](https://github.com/okou-ai/okou/issues/43216)) ([99d4e93](https://github.com/okou-ai/okou/commit/99d4e9344183b0268dae810d555c39f8573eccb1))

## [0.6.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.16...runner-storage-v0.6.17) (2026-10-27)

## [0.6.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.15...runner-storage-v0.6.16) (2026-10-26)

## [0.6.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.14...runner-storage-v0.6.15) (2026-10-26)

## [0.6.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.13...runner-storage-v0.6.14) (2026-10-26)

## [0.6.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.12...runner-storage-v0.6.13) (2026-10-26)

## [0.6.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.11...runner-storage-v0.6.12) (2026-10-26)

## [0.6.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.10...runner-storage-v0.6.11) (2026-10-25)

## [0.6.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.9...runner-storage-v0.6.10) (2026-10-25)


### Performance Improvements

* **runner:** index decoded mount ownership checks ([#42773](https://github.com/okou-ai/okou/issues/42773)) ([41e0886](https://github.com/okou-ai/okou/commit/41e088645e693f25d23daad3ad2ca4627e6ae4b1))

## [0.6.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.8...runner-storage-v0.6.9) (2026-10-25)

## [0.6.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.7...runner-storage-v0.6.8) (2026-10-24)


### Refactoring

* **runner:** remove decoded-v1 compatibility and migration ([#42753](https://github.com/okou-ai/okou/issues/42753)) ([cb66502](https://github.com/okou-ai/okou/commit/cb665021a8cd1b98cd493a9b34178145cfbc3456))

## [0.6.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.6...runner-storage-v0.6.7) (2026-10-24)


### Performance Improvements

* **runner:** pack and migrate decoded cache payloads ([#42706](https://github.com/okou-ai/okou/issues/42706)) ([794505c](https://github.com/okou-ai/okou/commit/794505c65589d18c4900e40e90fd9d678e54c0d5))

## [0.6.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.5...runner-storage-v0.6.6) (2026-10-23)

## [0.6.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.4...runner-storage-v0.6.5) (2026-10-23)


### Bug Fixes

* **runner-storage:** retain background-fill shutdown joins ([#42623](https://github.com/okou-ai/okou/issues/42623)) ([da7e2a5](https://github.com/okou-ai/okou/commit/da7e2a5ada0a4874719b9be13715a70f4bc98424))


### Refactoring

* **runner-storage:** retire decoded preparation selection bridge ([#42593](https://github.com/okou-ai/okou/issues/42593)) ([8be62d8](https://github.com/okou-ai/okou/commit/8be62d8fb6f2af70192a7e305a62b0e4c3e57b8e))
* **runner:** retire named instruction fingerprint compatibility ([#42626](https://github.com/okou-ai/okou/issues/42626)) ([364daef](https://github.com/okou-ai/okou/commit/364daef72931549bf823f05dfd2636d8d052032d))

## [0.6.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.3...runner-storage-v0.6.4) (2026-10-23)


### Refactoring

* **workflows:** prepare attachments outside storage ([#42563](https://github.com/okou-ai/okou/issues/42563)) ([c2d0e48](https://github.com/okou-ai/okou/commit/c2d0e488e938512e55dce8ab199046a7f16d7b1c))

## [0.6.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.2...runner-storage-v0.6.3) (2026-10-23)

## [0.6.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.1...runner-storage-v0.6.2) (2026-10-23)


### Performance Improvements

* **storage:** activate wider decoded memory capacity ([#42525](https://github.com/okou-ai/okou/issues/42525)) ([c543b80](https://github.com/okou-ai/okou/commit/c543b801f746ba86764ed825ae177960e1bd3fcd))

## [0.6.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.6.0...runner-storage-v0.6.1) (2026-10-23)


### Bug Fixes

* **runner:** join accepted fresh archive work during teardown ([#42501](https://github.com/okou-ai/okou/issues/42501)) ([41fea75](https://github.com/okou-ai/okou/commit/41fea75afe9f758e58738a82065b3f9fedf39db2))

## [0.6.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.31...runner-storage-v0.6.0) (2026-10-23)


### Features

* **storage:** prepare wider decoded memory readers ([#42504](https://github.com/okou-ai/okou/issues/42504)) ([9fbbccc](https://github.com/okou-ai/okou/commit/9fbbccc221bd19847e65b6e5622ba639fba596fc))

## [0.5.31](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.30...runner-storage-v0.5.31) (2026-10-23)

## [0.5.30](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.29...runner-storage-v0.5.30) (2026-10-22)

## [0.5.29](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.28...runner-storage-v0.5.29) (2026-10-22)

## [0.5.28](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.27...runner-storage-v0.5.28) (2026-10-21)

## [0.5.27](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.26...runner-storage-v0.5.27) (2026-10-21)

## [0.5.26](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.25...runner-storage-v0.5.26) (2026-10-21)

## [0.5.25](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.24...runner-storage-v0.5.25) (2026-10-20)


### Refactoring

* **runner-storage:** converge processed group failure retirement ([#41921](https://github.com/okou-ai/okou/issues/41921)) ([42179f5](https://github.com/okou-ai/okou/commit/42179f50155d8cd316b6ed91955b08bdb7d042d3))

## [0.5.24](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.23...runner-storage-v0.5.24) (2026-10-20)


### Refactoring

* retire agent instruction storage ([#41860](https://github.com/okou-ai/okou/issues/41860)) ([b4a90a6](https://github.com/okou-ai/okou/commit/b4a90a6b3f79527f91836df6a2bcc8fe81c622e8))

## [0.5.23](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.22...runner-storage-v0.5.23) (2026-10-20)

## [0.5.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.21...runner-storage-v0.5.22) (2026-10-20)

## [0.5.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.20...runner-storage-v0.5.21) (2026-10-20)

## [0.5.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.19...runner-storage-v0.5.20) (2026-10-20)

## [0.5.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.18...runner-storage-v0.5.19) (2026-10-19)

## [0.5.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.17...runner-storage-v0.5.18) (2026-10-19)

## [0.5.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.16...runner-storage-v0.5.17) (2026-10-19)

## [0.5.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.15...runner-storage-v0.5.16) (2026-10-19)

## [0.5.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.14...runner-storage-v0.5.15) (2026-10-19)

## [0.5.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.13...runner-storage-v0.5.14) (2026-10-17)

## [0.5.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.12...runner-storage-v0.5.13) (2026-10-17)

## [0.5.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.11...runner-storage-v0.5.12) (2026-10-17)

## [0.5.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.10...runner-storage-v0.5.11) (2026-10-17)


### Refactoring

* **runner-storage:** converge archive publication cleanup ([#40792](https://github.com/okou-ai/okou/issues/40792)) ([5ca0b46](https://github.com/okou-ai/okou/commit/5ca0b463c3cae06279f7e44839a527f9d3e88a81))

## [0.5.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.9...runner-storage-v0.5.10) (2026-10-16)


### Refactoring

* **runner-storage:** converge template download error cleanup ([#40743](https://github.com/okou-ai/okou/issues/40743)) ([5cbe760](https://github.com/okou-ai/okou/commit/5cbe76087f8057f7bd30fe1ba2e3fbb9ea926e64))
* **runner-storage:** make decoded cache lookup outcomes explicit ([#40744](https://github.com/okou-ai/okou/issues/40744)) ([423c1b8](https://github.com/okou-ai/okou/commit/423c1b8033bff9fcbf3753be1ae12adf1692b29f))
* **runner:** express storage eviction accounting as domain outcomes ([#40765](https://github.com/okou-ai/okou/issues/40765)) ([d3ad8e7](https://github.com/okou-ai/okou/commit/d3ad8e7967d5290fbe55d278918a92808b1b5ae5))

## [0.5.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.8...runner-storage-v0.5.9) (2026-10-16)


### Refactoring

* **runner-storage:** converge multipart scheduler failure retirement ([#40665](https://github.com/okou-ai/okou/issues/40665)) ([de324d4](https://github.com/okou-ai/okou/commit/de324d44248ae8060d183a371978a351700a34f7))

## [0.5.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.7...runner-storage-v0.5.8) (2026-10-16)


### Refactoring

* **runner-storage:** share guest staging batch limit policy ([#40610](https://github.com/okou-ai/okou/issues/40610)) ([8547dba](https://github.com/okou-ai/okou/commit/8547dba8b38a068ac0102a40e90a9d17d467681b))

## [0.5.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.6...runner-storage-v0.5.7) (2026-10-16)

## [0.5.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.5...runner-storage-v0.5.6) (2026-10-15)


### Refactoring

* **runner-storage:** encode nonempty archive target groups ([#40446](https://github.com/okou-ai/okou/issues/40446)) ([9cfe624](https://github.com/okou-ai/okou/commit/9cfe6249dc62a8352b1ce184cbc717ebf6111f31))
* **runner-storage:** pair fresh staging payloads with retained permits ([#40447](https://github.com/okou-ai/okou/issues/40447)) ([e8f6338](https://github.com/okou-ai/okou/commit/e8f6338d5758e0f0f9400c1283d47685fd6bdf49))

## [0.5.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.4...runner-storage-v0.5.5) (2026-10-15)

## [0.5.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.3...runner-storage-v0.5.4) (2026-10-15)

## [0.5.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.2...runner-storage-v0.5.3) (2026-10-15)

## [0.5.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.1...runner-storage-v0.5.2) (2026-10-15)

## [0.5.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.5.0...runner-storage-v0.5.1) (2026-10-15)

## [0.5.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.22...runner-storage-v0.5.0) (2026-10-15)


### Features

* **runner:** record home outcomes through sandbox operations ([#40086](https://github.com/okou-ai/okou/issues/40086)) ([4118750](https://github.com/okou-ai/okou/commit/4118750fb48f30654288719da44c30ae8dc08a68))

## [0.4.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.21...runner-storage-v0.4.22) (2026-10-14)

## [0.4.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.20...runner-storage-v0.4.21) (2026-10-14)

## [0.4.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.19...runner-storage-v0.4.20) (2026-10-14)


### Refactoring

* **rust:** share raw http fixtures across runner domains ([#40010](https://github.com/okou-ai/okou/issues/40010)) ([bc8950d](https://github.com/okou-ai/okou/commit/bc8950d2cb9217419e0fce358dccf2d028b25076))

## [0.4.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.18...runner-storage-v0.4.19) (2026-10-14)

## [0.4.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.17...runner-storage-v0.4.18) (2026-10-14)

## [0.4.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.16...runner-storage-v0.4.17) (2026-10-14)

## [0.4.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.15...runner-storage-v0.4.16) (2026-10-14)

## [0.4.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.14...runner-storage-v0.4.15) (2026-10-13)

## [0.4.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.13...runner-storage-v0.4.14) (2026-10-13)

## [0.4.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.12...runner-storage-v0.4.13) (2026-10-13)

## [0.4.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.11...runner-storage-v0.4.12) (2026-10-13)

## [0.4.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.10...runner-storage-v0.4.11) (2026-10-13)


### Bug Fixes

* **runner:** isolate cached template transfers and report ci timeouts ([#39494](https://github.com/okou-ai/okou/issues/39494)) ([2bef8ac](https://github.com/okou-ai/okou/commit/2bef8ac573e047ab16351df6a1655d7401174f40))

## [0.4.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.9...runner-storage-v0.4.10) (2026-10-12)

## [0.4.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.8...runner-storage-v0.4.9) (2026-10-12)

## [0.4.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.7...runner-storage-v0.4.8) (2026-10-12)

## [0.4.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.6...runner-storage-v0.4.7) (2026-10-12)

## [0.4.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.5...runner-storage-v0.4.6) (2026-10-12)

## [0.4.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.4...runner-storage-v0.4.5) (2026-10-12)

## [0.4.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.3...runner-storage-v0.4.4) (2026-10-11)


### Performance Improvements

* **runner-lifecycle:** decouple storage fingerprint contracts ([#39056](https://github.com/okou-ai/okou/issues/39056)) ([24f6151](https://github.com/okou-ai/okou/commit/24f61511de54a9e5c8c06391344cf67d897b51bd))

## [0.4.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.2...runner-storage-v0.4.3) (2026-10-11)


### Performance Improvements

* **ci:** exclude audited test modules from runner binary inputs ([#38755](https://github.com/okou-ai/okou/issues/38755)) ([6ca9649](https://github.com/okou-ai/okou/commit/6ca96493c23cbe8d983a0bab2d237900258f57b0))

## [0.4.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.1...runner-storage-v0.4.2) (2026-10-10)


### Refactoring

* **runner-storage:** centralize bounded object-download retry scheduling ([#38730](https://github.com/okou-ai/okou/issues/38730)) ([1e78c25](https://github.com/okou-ai/okou/commit/1e78c25bde7f27f07c062f28021f8e656d4dfebb))


### Performance Improvements

* **test:** reduce redundant filesystem fixture work ([#38680](https://github.com/okou-ai/okou/issues/38680)) ([a625535](https://github.com/okou-ai/okou/commit/a625535e7607a25c3bb67c89364466b5305c637c))

## [0.4.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.4.0...runner-storage-v0.4.1) (2026-10-10)

## [0.4.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.3.3...runner-storage-v0.4.0) (2026-10-10)


### Features

* **runner:** retain home images with verified history ([#38498](https://github.com/okou-ai/okou/issues/38498)) ([8b100e4](https://github.com/okou-ai/okou/commit/8b100e433e5933242c418dbfe1c1f3efd15a9b87))

## [0.3.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.3.2...runner-storage-v0.3.3) (2026-10-10)

## [0.3.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.3.1...runner-storage-v0.3.2) (2026-10-10)

## [0.3.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.3.0...runner-storage-v0.3.1) (2026-10-10)


### Performance Improvements

* **storage:** activate bounded large decoded storage (2/2) ([#38420](https://github.com/okou-ai/okou/issues/38420)) ([f7923e0](https://github.com/okou-ai/okou/commit/f7923e0524b6ead555699ab520036e0c7d34dd28))

## [0.3.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.11...runner-storage-v0.3.0) (2026-10-09)


### Features

* **storage:** prepare large decoded storage readers (1/2) ([#38396](https://github.com/okou-ai/okou/issues/38396)) ([fe12503](https://github.com/okou-ai/okou/commit/fe12503564388499b06ba2b42f45b33fe641a032))

## [0.2.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.10...runner-storage-v0.2.11) (2026-10-09)


### Documentation

* keep reusable engineering standards and remove feature records ([#38387](https://github.com/okou-ai/okou/issues/38387)) ([6507d86](https://github.com/okou-ai/okou/commit/6507d86c83ca37e7a8790e4efd66eb6a84267295))

## [0.2.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.9...runner-storage-v0.2.10) (2026-10-09)

## [0.2.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.8...runner-storage-v0.2.9) (2026-10-09)


### Refactoring

* **runner:** move storage-cache gc into runner-storage ([#38285](https://github.com/okou-ai/okou/issues/38285)) ([ed47c2a](https://github.com/okou-ai/okou/commit/ed47c2aabb22c37ac87804de7f7c8206f8995794))

## [0.2.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.7...runner-storage-v0.2.8) (2026-10-09)

## [0.2.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.6...runner-storage-v0.2.7) (2026-10-08)

## [0.2.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.5...runner-storage-v0.2.6) (2026-10-08)

## [0.2.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.4...runner-storage-v0.2.5) (2026-10-08)


### Documentation

* **rust:** document public storage telemetry contract ([#37990](https://github.com/okou-ai/okou/issues/37990)) ([b175f81](https://github.com/okou-ai/okou/commit/b175f81cc9214c967b309b6372fdd74099149152))


### Refactoring

* assemble current run inputs without agent configuration ([#38004](https://github.com/okou-ai/okou/issues/38004)) ([22efd4b](https://github.com/okou-ai/okou/commit/22efd4b6b34872c0585a0d4c3778cb3b59d9d100))

## [0.2.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.3...runner-storage-v0.2.4) (2026-10-08)

## [0.2.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.2...runner-storage-v0.2.3) (2026-10-07)

## [0.2.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.1...runner-storage-v0.2.2) (2026-10-07)

## [0.2.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.2.0...runner-storage-v0.2.1) (2026-10-07)

## [0.2.0](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.27...runner-storage-v0.2.0) (2026-10-04)


### Features

* **observability:** log r2 keys only in runner-local info ([#37687](https://github.com/okou-ai/okou/issues/37687)) ([193f547](https://github.com/okou-ai/okou/commit/193f5472860eab1725897d976f25f6b70f3cb1c4))

## [0.1.27](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.26...runner-storage-v0.1.27) (2026-10-02)


### Bug Fixes

* **runner-storage:** retry transient archive download failures ([#37557](https://github.com/okou-ai/okou/issues/37557)) ([353e71f](https://github.com/okou-ai/okou/commit/353e71fd9f0c29bbc7718382d49f40f62484e05b))

## [0.1.26](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.25...runner-storage-v0.1.26) (2026-10-01)

## [0.1.25](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.24...runner-storage-v0.1.25) (2026-10-01)


### Refactoring

* **rust:** reuse host ignored-child harness in storage tests ([#37464](https://github.com/okou-ai/okou/issues/37464)) ([c3a0268](https://github.com/okou-ai/okou/commit/c3a0268098ef916b6d56681a377ecf8ff688445d))

## [0.1.24](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.23...runner-storage-v0.1.24) (2026-09-30)

## [0.1.23](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.22...runner-storage-v0.1.23) (2026-09-30)

## [0.1.22](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.21...runner-storage-v0.1.22) (2026-09-30)


### Refactoring

* **chat:** complete chat event v8 transition cleanup ([#37411](https://github.com/okou-ai/okou/issues/37411)) ([cd4aac5](https://github.com/okou-ai/okou/commit/cd4aac5fa635dd7f71eb82756529c5643c552cc9))

## [0.1.21](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.20...runner-storage-v0.1.21) (2026-09-30)


### Bug Fixes

* **runner-storage:** accept compressed archive size drift ([#37407](https://github.com/okou-ai/okou/issues/37407)) ([06257e9](https://github.com/okou-ai/okou/commit/06257e98eb4156d023629240d2035d16fef1e631))

## [0.1.20](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.19...runner-storage-v0.1.20) (2026-09-30)

## [0.1.19](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.18...runner-storage-v0.1.19) (2026-09-29)

## [0.1.18](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.17...runner-storage-v0.1.18) (2026-09-29)

## [0.1.17](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.16...runner-storage-v0.1.17) (2026-09-28)

## [0.1.16](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.15...runner-storage-v0.1.16) (2026-09-28)

## [0.1.15](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.14...runner-storage-v0.1.15) (2026-09-28)

## [0.1.14](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.13...runner-storage-v0.1.14) (2026-09-28)

## [0.1.13](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.12...runner-storage-v0.1.13) (2026-09-27)

## [0.1.12](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.11...runner-storage-v0.1.12) (2026-09-26)

## [0.1.11](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.10...runner-storage-v0.1.11) (2026-09-25)

## [0.1.10](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.9...runner-storage-v0.1.10) (2026-09-25)

## [0.1.9](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.8...runner-storage-v0.1.9) (2026-09-25)

## [0.1.8](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.7...runner-storage-v0.1.8) (2026-09-25)

## [0.1.7](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.6...runner-storage-v0.1.7) (2026-09-24)

## [0.1.6](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.5...runner-storage-v0.1.6) (2026-09-24)

## [0.1.5](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.4...runner-storage-v0.1.5) (2026-09-24)

## [0.1.4](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.3...runner-storage-v0.1.4) (2026-09-23)

## [0.1.3](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.2...runner-storage-v0.1.3) (2026-09-23)

## [0.1.2](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.1...runner-storage-v0.1.2) (2026-09-23)


### Bug Fixes

* **runner:** use decoded files in mixed archive groups ([#36247](https://github.com/okou-ai/okou/issues/36247)) ([7a9f87e](https://github.com/okou-ai/okou/commit/7a9f87e4905e2127969b8822c93e043be7fc2389))


### Documentation

* **runner-storage:** clarify deferred cache work lifecycle ([#36225](https://github.com/okou-ai/okou/issues/36225)) ([0a3b00a](https://github.com/okou-ai/okou/commit/0a3b00a5619fcb3c259af3320cba9e1f5b203b12))

## [0.1.1](https://github.com/okou-ai/okou/compare/runner-storage-v0.1.0...runner-storage-v0.1.1) (2026-09-23)


### Refactoring

* **runner:** extract runner-storage domain crate ([#36190](https://github.com/okou-ai/okou/issues/36190)) ([25fdd3f](https://github.com/okou-ai/okou/commit/25fdd3f7c8116b3687074d1c0d4f02dbb9b973f3))
