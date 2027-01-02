# Changelog

## [0.24.26](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.25...runner-lifecycle-v0.24.26) (2027-01-02)

## [0.24.25](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.24...runner-lifecycle-v0.24.25) (2027-01-02)

## [0.24.24](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.23...runner-lifecycle-v0.24.24) (2027-01-02)

## [0.24.23](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.22...runner-lifecycle-v0.24.23) (2027-01-01)

## [0.24.22](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.21...runner-lifecycle-v0.24.22) (2026-12-31)

## [0.24.21](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.20...runner-lifecycle-v0.24.21) (2026-12-31)

## [0.24.20](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.19...runner-lifecycle-v0.24.20) (2026-12-31)

## [0.24.19](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.18...runner-lifecycle-v0.24.19) (2026-12-30)


### Performance Improvements

* **runner:** stop read-only lock churn, retire locks on eviction, and batch gc scans ([#61484](https://github.com/okou-ai/okou/issues/61484)) ([79f7120](https://github.com/okou-ai/okou/commit/79f712034a2483418e368d6965c2b62e5ba759ce))

## [0.24.18](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.17...runner-lifecycle-v0.24.18) (2026-12-30)


### Bug Fixes

* **runner,api:** prevent stale parked sandboxes and caches from skipping a completed turn ([#61325](https://github.com/okou-ai/okou/issues/61325)) ([c8bbc4c](https://github.com/okou-ai/okou/commit/c8bbc4c8801c48d684caa888c6e163e7f965271a))

## [0.24.17](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.16...runner-lifecycle-v0.24.17) (2026-12-29)


### Bug Fixes

* **runner:** preserve home continuity across rolling upgrades ([#61128](https://github.com/okou-ai/okou/issues/61128)) ([f9e2608](https://github.com/okou-ai/okou/commit/f9e260803bd695c8d37a55e986cc3ded3284ed1a))

## [0.24.16](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.15...runner-lifecycle-v0.24.16) (2026-12-29)

## [0.24.15](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.14...runner-lifecycle-v0.24.15) (2026-12-29)


### Bug Fixes

* **okou-node:** launch interactive agents without injecting hooks ([#60881](https://github.com/okou-ai/okou/issues/60881)) ([e977a81](https://github.com/okou-ai/okou/commit/e977a81cac6d8a77536395105bdb3a2c229aba61))

## [0.24.14](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.13...runner-lifecycle-v0.24.14) (2026-12-29)


### Bug Fixes

* **runner:** skip repeated staging of unchanged invalid session files ([#60879](https://github.com/okou-ai/okou/issues/60879)) ([1f1b229](https://github.com/okou-ai/okou/commit/1f1b22997ee630d124970bc43e62d93592fb2880))

## [0.24.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.12...runner-lifecycle-v0.24.13) (2026-12-29)

## [0.24.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.11...runner-lifecycle-v0.24.12) (2026-12-28)


### Bug Fixes

* **runner:** preserve home handoffs and distinguish session backup failures ([#60486](https://github.com/okou-ai/okou/issues/60486)) ([0be1d78](https://github.com/okou-ai/okou/commit/0be1d7871fed80b2acc6614ad6fb8f8c8acb45f9))

## [0.24.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.10...runner-lifecycle-v0.24.11) (2026-12-28)

## [0.24.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.9...runner-lifecycle-v0.24.10) (2026-12-28)

## [0.24.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.8...runner-lifecycle-v0.24.9) (2026-12-28)

## [0.24.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.7...runner-lifecycle-v0.24.8) (2026-12-25)

## [0.24.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.6...runner-lifecycle-v0.24.7) (2026-12-25)

## [0.24.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.5...runner-lifecycle-v0.24.6) (2026-12-24)

## [0.24.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.4...runner-lifecycle-v0.24.5) (2026-12-24)

## [0.24.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.3...runner-lifecycle-v0.24.4) (2026-12-24)


### Bug Fixes

* **runner:** log missing home cache storage fingerprints at info ([#59135](https://github.com/okou-ai/okou/issues/59135)) ([1402ca1](https://github.com/okou-ai/okou/commit/1402ca162042a23ef4bfc73d2a610b8ebdffa54e))

## [0.24.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.2...runner-lifecycle-v0.24.3) (2026-12-23)

## [0.24.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.1...runner-lifecycle-v0.24.2) (2026-12-23)

## [0.24.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.24.0...runner-lifecycle-v0.24.1) (2026-12-23)

## [0.24.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.23.3...runner-lifecycle-v0.24.0) (2026-12-23)


### Features

* **runner:** report local session migration failure reasons ([#58824](https://github.com/okou-ai/okou/issues/58824)) ([d04bd51](https://github.com/okou-ai/okou/commit/d04bd51ed2ea665f1418d06165f7975d715c99c9))

## [0.23.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.23.2...runner-lifecycle-v0.23.3) (2026-12-22)


### Bug Fixes

* **runner:** hand off home when a direct successor arrives before finalization ([#58683](https://github.com/okou-ai/okou/issues/58683)) ([35cf0f6](https://github.com/okou-ai/okou/commit/35cf0f60ba8fb5d581da6d53b1b1bc3eec61f7fc))

## [0.23.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.23.1...runner-lifecycle-v0.23.2) (2026-12-22)


### Performance Improvements

* **runner:** reclaim temporary shared memory files before sandbox reuse ([#58451](https://github.com/okou-ai/okou/issues/58451)) ([35b1e38](https://github.com/okou-ai/okou/commit/35b1e386d560f99a016be6c119d9f5eed68921df))

## [0.23.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.23.0...runner-lifecycle-v0.23.1) (2026-12-22)

## [0.23.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.7...runner-lifecycle-v0.23.0) (2026-12-22)


### Features

* **runner:** stage sessions on home eviction and upload asynchronously ([#58075](https://github.com/okou-ai/okou/issues/58075)) ([85d4f8e](https://github.com/okou-ai/okou/commit/85d4f8e115b47114932850e4ea211bda32da9349))

## [0.22.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.6...runner-lifecycle-v0.22.7) (2026-12-22)


### Bug Fixes

* **runner:** raise home cache gc watermarks to protect fresh allocations ([#58341](https://github.com/okou-ai/okou/issues/58341)) ([a5f02a5](https://github.com/okou-ai/okou/commit/a5f02a51683c7ebf0a154b9c583a7b3a200a38c5))
* **runner:** summarize missing storage fingerprints once per home cache scan ([#58293](https://github.com/okou-ai/okou/issues/58293)) ([6606815](https://github.com/okou-ai/okou/commit/66068157302a814eaecce15e6b67800bb0783221))

## [0.22.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.5...runner-lifecycle-v0.22.6) (2026-12-21)

## [0.22.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.4...runner-lifecycle-v0.22.5) (2026-12-21)

## [0.22.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.3...runner-lifecycle-v0.22.4) (2026-12-20)

## [0.22.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.2...runner-lifecycle-v0.22.3) (2026-12-20)

## [0.22.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.1...runner-lifecycle-v0.22.2) (2026-12-20)

## [0.22.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.22.0...runner-lifecycle-v0.22.1) (2026-12-20)

## [0.22.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.7...runner-lifecycle-v0.22.0) (2026-12-20)


### Features

* **runner:** export versionless session archives offline ([#57587](https://github.com/okou-ai/okou/issues/57587)) ([28b5eda](https://github.com/okou-ai/okou/commit/28b5eda30ccf064ef786a1361112a228fdc4ed0c))

## [0.21.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.6...runner-lifecycle-v0.21.7) (2026-12-20)


### Refactoring

* **runner:** retire startup template mounts ([#57875](https://github.com/okou-ai/okou/issues/57875)) ([af97cf4](https://github.com/okou-ai/okou/commit/af97cf49bb11b021e84d9dda68a16e32c9c92a76))

## [0.21.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.5...runner-lifecycle-v0.21.6) (2026-12-19)

## [0.21.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.4...runner-lifecycle-v0.21.5) (2026-12-19)

## [0.21.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.3...runner-lifecycle-v0.21.4) (2026-12-18)

## [0.21.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.2...runner-lifecycle-v0.21.3) (2026-12-18)

## [0.21.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.1...runner-lifecycle-v0.21.2) (2026-12-17)

## [0.21.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.21.0...runner-lifecycle-v0.21.1) (2026-12-17)

## [0.21.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.31...runner-lifecycle-v0.21.0) (2026-12-17)


### Features

* **runner:** recover the current session when the guest home stays full ([#57196](https://github.com/okou-ai/okou/issues/57196)) ([cd07a2b](https://github.com/okou-ai/okou/commit/cd07a2b5c59af83b9b55d7d82aaf208937cf1d3f))

## [0.20.31](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.30...runner-lifecycle-v0.20.31) (2026-12-17)


### Refactoring

* **runner:** read slim home cache metadata and tolerant storage hints ([#57162](https://github.com/okou-ai/okou/issues/57162)) ([c69d942](https://github.com/okou-ai/okou/commit/c69d9423b1d33b1b9c52759b8e08aa599351a94e))
* **runner:** write slim home cache metadata and remove legacy fields ([#57187](https://github.com/okou-ai/okou/issues/57187)) ([53f404f](https://github.com/okou-ai/okou/commit/53f404fc454206459bf229baf82df50e751d35d9))

## [0.20.30](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.29...runner-lifecycle-v0.20.30) (2026-12-16)


### Refactoring

* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))

## [0.20.29](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.28...runner-lifecycle-v0.20.29) (2026-12-16)

## [0.20.28](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.27...runner-lifecycle-v0.20.28) (2026-12-16)

## [0.20.27](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.26...runner-lifecycle-v0.20.27) (2026-12-16)


### Refactoring

* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))

## [0.20.26](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.25...runner-lifecycle-v0.20.26) (2026-12-16)


### Performance Improvements

* **runner:** prioritize cold large home images under disk pressure ([#56879](https://github.com/okou-ai/okou/issues/56879)) ([d3cd48e](https://github.com/okou-ai/okou/commit/d3cd48ebfbdc4f68d38e95f0b7762715fe901125))

## [0.20.25](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.24...runner-lifecycle-v0.20.25) (2026-12-16)

## [0.20.24](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.23...runner-lifecycle-v0.20.24) (2026-12-16)

## [0.20.23](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.22...runner-lifecycle-v0.20.23) (2026-12-15)

## [0.20.22](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.21...runner-lifecycle-v0.20.22) (2026-12-15)


### Bug Fixes

* prioritize home reuse during runner drain and dispatch handoff ([#56680](https://github.com/okou-ai/okou/issues/56680)) ([e92f707](https://github.com/okou-ai/okou/commit/e92f707b0f74fbdfc17982293b9d1f42ebf810f3))

## [0.20.21](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.20...runner-lifecycle-v0.20.21) (2026-12-15)

## [0.20.20](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.19...runner-lifecycle-v0.20.20) (2026-12-15)


### Documentation

* **runner:** clarify idle entry ownership during admission and handoff ([#56544](https://github.com/okou-ai/okou/issues/56544)) ([1bb1b12](https://github.com/okou-ai/okou/commit/1bb1b12b00337849c171734f123d8b93c587348f))


### Performance Improvements

* **runner:** validate home cache metadata once per read ([#56545](https://github.com/okou-ai/okou/issues/56545)) ([4b5c211](https://github.com/okou-ai/okou/commit/4b5c211aa6450ce6e8074bb11b0e77fe4124321a))

## [0.20.19](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.18...runner-lifecycle-v0.20.19) (2026-12-15)

## [0.20.18](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.17...runner-lifecycle-v0.20.18) (2026-12-15)


### Documentation

* **runner:** distinguish idle cleanup completion from confirmed process exit ([#56535](https://github.com/okou-ai/okou/issues/56535)) ([147f23e](https://github.com/okou-ai/okou/commit/147f23e56c63eb4b7b9f22c4326456cc1214e802))

## [0.20.17](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.16...runner-lifecycle-v0.20.17) (2026-12-15)

## [0.20.16](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.15...runner-lifecycle-v0.20.16) (2026-12-14)

## [0.20.15](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.14...runner-lifecycle-v0.20.15) (2026-12-14)

## [0.20.14](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.13...runner-lifecycle-v0.20.14) (2026-12-14)

## [0.20.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.12...runner-lifecycle-v0.20.13) (2026-12-13)

## [0.20.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.11...runner-lifecycle-v0.20.12) (2026-12-13)

## [0.20.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.10...runner-lifecycle-v0.20.11) (2026-12-13)

## [0.20.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.9...runner-lifecycle-v0.20.10) (2026-12-13)

## [0.20.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.8...runner-lifecycle-v0.20.9) (2026-12-13)

## [0.20.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.7...runner-lifecycle-v0.20.8) (2026-12-13)

## [0.20.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.6...runner-lifecycle-v0.20.7) (2026-12-12)

## [0.20.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.5...runner-lifecycle-v0.20.6) (2026-12-11)

## [0.20.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.4...runner-lifecycle-v0.20.5) (2026-12-11)


### Bug Fixes

* **runner:** wait for local home image reclamation ([#55719](https://github.com/okou-ai/okou/issues/55719)) ([4290e18](https://github.com/okou-ai/okou/commit/4290e18cab467c5ac18962a31e436ecde67260da))

## [0.20.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.3...runner-lifecycle-v0.20.4) (2026-12-11)

## [0.20.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.2...runner-lifecycle-v0.20.3) (2026-12-11)

## [0.20.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.1...runner-lifecycle-v0.20.2) (2026-12-11)

## [0.20.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.20.0...runner-lifecycle-v0.20.1) (2026-12-11)


### Bug Fixes

* **runner:** gate ephemeral tasks on host memory ([#55651](https://github.com/okou-ai/okou/issues/55651)) ([9e24ea6](https://github.com/okou-ai/okou/commit/9e24ea6a6b7b5b4bfdceea3288974476571098e2))

## [0.20.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.39...runner-lifecycle-v0.20.0) (2026-12-11)


### Features

* **runner:** execute ephemeral sandbox tasks ([#55561](https://github.com/okou-ai/okou/issues/55561)) ([adee8a8](https://github.com/okou-ai/okou/commit/adee8a80a4ddfaafe13ad3d7f04869f3c7f9c633))

## [0.19.39](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.38...runner-lifecycle-v0.19.39) (2026-12-10)

## [0.19.38](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.37...runner-lifecycle-v0.19.38) (2026-12-10)

## [0.19.37](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.36...runner-lifecycle-v0.19.37) (2026-12-10)

## [0.19.36](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.35...runner-lifecycle-v0.19.36) (2026-12-09)

## [0.19.35](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.34...runner-lifecycle-v0.19.35) (2026-12-09)

## [0.19.34](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.33...runner-lifecycle-v0.19.34) (2026-12-09)

## [0.19.33](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.32...runner-lifecycle-v0.19.33) (2026-12-09)

## [0.19.32](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.31...runner-lifecycle-v0.19.32) (2026-12-09)

## [0.19.31](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.30...runner-lifecycle-v0.19.31) (2026-12-08)

## [0.19.30](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.29...runner-lifecycle-v0.19.30) (2026-12-08)

## [0.19.29](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.28...runner-lifecycle-v0.19.29) (2026-12-08)

## [0.19.28](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.27...runner-lifecycle-v0.19.28) (2026-12-07)

## [0.19.27](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.26...runner-lifecycle-v0.19.27) (2026-12-07)

## [0.19.26](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.25...runner-lifecycle-v0.19.26) (2026-12-07)

## [0.19.25](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.24...runner-lifecycle-v0.19.25) (2026-12-07)

## [0.19.24](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.23...runner-lifecycle-v0.19.24) (2026-12-07)

## [0.19.23](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.22...runner-lifecycle-v0.19.23) (2026-12-07)

## [0.19.22](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.21...runner-lifecycle-v0.19.22) (2026-12-07)

## [0.19.21](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.20...runner-lifecycle-v0.19.21) (2026-12-06)

## [0.19.20](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.19...runner-lifecycle-v0.19.20) (2026-12-06)

## [0.19.19](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.18...runner-lifecycle-v0.19.19) (2026-12-06)

## [0.19.18](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.17...runner-lifecycle-v0.19.18) (2026-12-06)

## [0.19.17](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.16...runner-lifecycle-v0.19.17) (2026-12-05)

## [0.19.16](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.15...runner-lifecycle-v0.19.16) (2026-12-04)


### Refactoring

* **runner-lifecycle:** share exact idle sandbox reservation ([#54315](https://github.com/okou-ai/okou/issues/54315)) ([ae88510](https://github.com/okou-ai/okou/commit/ae885107f25aea85bdf91add8a89805d96824f4c))

## [0.19.15](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.14...runner-lifecycle-v0.19.15) (2026-12-04)

## [0.19.14](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.13...runner-lifecycle-v0.19.14) (2026-12-04)

## [0.19.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.12...runner-lifecycle-v0.19.13) (2026-12-04)


### Refactoring

* **runner-lifecycle:** share active run registration ([#53580](https://github.com/okou-ai/okou/issues/53580)) ([b04eae7](https://github.com/okou-ai/okou/commit/b04eae7c33f887ef5dce0a70bb8ed17557015b53))
* **runner-lifecycle:** share conditional run status updates ([#54055](https://github.com/okou-ai/okou/issues/54055)) ([1316e85](https://github.com/okou-ai/okou/commit/1316e85fca0f23d61b53ab2e7e9642fa8c817310))

## [0.19.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.11...runner-lifecycle-v0.19.12) (2026-12-03)

## [0.19.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.10...runner-lifecycle-v0.19.11) (2026-12-03)

## [0.19.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.9...runner-lifecycle-v0.19.10) (2026-12-03)

## [0.19.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.8...runner-lifecycle-v0.19.9) (2026-12-03)

## [0.19.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.7...runner-lifecycle-v0.19.8) (2026-12-03)

## [0.19.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.6...runner-lifecycle-v0.19.7) (2026-12-02)


### Refactoring

* **runner:** reuse the committed home cache projection in heartbeats ([#53022](https://github.com/okou-ai/okou/issues/53022)) ([417008e](https://github.com/okou-ai/okou/commit/417008ee982dbf91c4ad94a7271b2c3182c0f238))

## [0.19.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.5...runner-lifecycle-v0.19.6) (2026-12-02)

## [0.19.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.4...runner-lifecycle-v0.19.5) (2026-12-02)

## [0.19.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.3...runner-lifecycle-v0.19.4) (2026-12-02)

## [0.19.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.2...runner-lifecycle-v0.19.3) (2026-12-02)

## [0.19.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.1...runner-lifecycle-v0.19.2) (2026-12-02)


### Bug Fixes

* **runner:** hold the base-directory lock through status writes ([#52533](https://github.com/okou-ai/okou/issues/52533)) ([25be3b1](https://github.com/okou-ai/okou/commit/25be3b111fd8e989506afdff9cc13e20f0119c92))

## [0.19.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.19.0...runner-lifecycle-v0.19.1) (2026-12-01)


### Bug Fixes

* **runner:** compare home publication retry metadata by value ([#52415](https://github.com/okou-ai/okou/issues/52415)) ([faee7ba](https://github.com/okou-ai/okou/commit/faee7baee662c7ca7c47510bbf5ea9656f038fd1))

## [0.19.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.73...runner-lifecycle-v0.19.0) (2026-12-01)


### Features

* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))

## [0.18.73](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.72...runner-lifecycle-v0.18.73) (2026-12-01)

## [0.18.72](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.71...runner-lifecycle-v0.18.72) (2026-12-01)

## [0.18.71](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.70...runner-lifecycle-v0.18.71) (2026-12-01)

## [0.18.70](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.69...runner-lifecycle-v0.18.70) (2026-12-01)

## [0.18.69](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.68...runner-lifecycle-v0.18.69) (2026-12-01)

## [0.18.68](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.67...runner-lifecycle-v0.18.68) (2026-12-01)

## [0.18.67](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.66...runner-lifecycle-v0.18.67) (2026-12-01)

## [0.18.66](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.65...runner-lifecycle-v0.18.66) (2026-11-30)

## [0.18.65](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.64...runner-lifecycle-v0.18.65) (2026-11-30)


### Refactoring

* **runner-lifecycle:** share idle retirement backing capture ([#52096](https://github.com/okou-ai/okou/issues/52096)) ([25885c3](https://github.com/okou-ai/okou/commit/25885c3ee127e50af2cf8e785d12810f5f1ad32e))

## [0.18.64](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.63...runner-lifecycle-v0.18.64) (2026-11-30)

## [0.18.63](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.62...runner-lifecycle-v0.18.63) (2026-11-30)

## [0.18.62](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.61...runner-lifecycle-v0.18.62) (2026-11-30)

## [0.18.61](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.60...runner-lifecycle-v0.18.61) (2026-11-30)

## [0.18.60](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.59...runner-lifecycle-v0.18.60) (2026-11-29)

## [0.18.59](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.58...runner-lifecycle-v0.18.59) (2026-11-29)


### Refactoring

* **runner-lifecycle:** share guarded idle resource transfer ([#51860](https://github.com/okou-ai/okou/issues/51860)) ([80d4b68](https://github.com/okou-ai/okou/commit/80d4b6866a7cc7da14729df4d96ebc442eba17c4))

## [0.18.58](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.57...runner-lifecycle-v0.18.58) (2026-11-28)

## [0.18.57](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.56...runner-lifecycle-v0.18.57) (2026-11-28)

## [0.18.56](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.55...runner-lifecycle-v0.18.56) (2026-11-28)

## [0.18.55](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.54...runner-lifecycle-v0.18.55) (2026-11-28)

## [0.18.54](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.53...runner-lifecycle-v0.18.54) (2026-11-28)

## [0.18.53](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.52...runner-lifecycle-v0.18.53) (2026-11-27)

## [0.18.52](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.51...runner-lifecycle-v0.18.52) (2026-11-27)

## [0.18.51](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.50...runner-lifecycle-v0.18.51) (2026-11-27)

## [0.18.50](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.49...runner-lifecycle-v0.18.50) (2026-11-27)

## [0.18.49](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.48...runner-lifecycle-v0.18.49) (2026-11-27)

## [0.18.48](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.47...runner-lifecycle-v0.18.48) (2026-11-27)

## [0.18.47](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.46...runner-lifecycle-v0.18.47) (2026-11-27)

## [0.18.46](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.45...runner-lifecycle-v0.18.46) (2026-11-27)

## [0.18.45](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.44...runner-lifecycle-v0.18.45) (2026-11-27)

## [0.18.44](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.43...runner-lifecycle-v0.18.44) (2026-11-27)

## [0.18.43](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.42...runner-lifecycle-v0.18.43) (2026-11-26)

## [0.18.42](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.41...runner-lifecycle-v0.18.42) (2026-11-26)

## [0.18.41](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.40...runner-lifecycle-v0.18.41) (2026-11-26)

## [0.18.40](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.39...runner-lifecycle-v0.18.40) (2026-11-26)

## [0.18.39](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.38...runner-lifecycle-v0.18.39) (2026-11-25)

## [0.18.38](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.37...runner-lifecycle-v0.18.38) (2026-11-24)

## [0.18.37](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.36...runner-lifecycle-v0.18.37) (2026-11-24)


### Refactoring

* **runner:** share bounded inotify readiness handling ([#50579](https://github.com/okou-ai/okou/issues/50579)) ([1920abe](https://github.com/okou-ai/okou/commit/1920abef18cfd8340f86c5294de511cb139320f6))

## [0.18.36](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.35...runner-lifecycle-v0.18.36) (2026-11-24)

## [0.18.35](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.34...runner-lifecycle-v0.18.35) (2026-11-24)

## [0.18.34](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.33...runner-lifecycle-v0.18.34) (2026-11-24)

## [0.18.33](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.32...runner-lifecycle-v0.18.33) (2026-11-24)


### Bug Fixes

* **runner:** reuse finalizing home for new native sessions ([#50441](https://github.com/okou-ai/okou/issues/50441)) ([7b1d40e](https://github.com/okou-ai/okou/commit/7b1d40ea54326a99bf2140381261f8e8cb301939))

## [0.18.32](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.31...runner-lifecycle-v0.18.32) (2026-11-24)

## [0.18.31](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.30...runner-lifecycle-v0.18.31) (2026-11-23)

## [0.18.30](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.29...runner-lifecycle-v0.18.30) (2026-11-23)


### Refactoring

* **runner:** share finalizing handoff candidate construction ([#50312](https://github.com/okou-ai/okou/issues/50312)) ([0e2b6e2](https://github.com/okou-ai/okou/commit/0e2b6e2ae045b1411030be7a8d6fcb0665abb016))

## [0.18.29](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.28...runner-lifecycle-v0.18.29) (2026-11-23)

## [0.18.28](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.27...runner-lifecycle-v0.18.28) (2026-11-23)


### Refactoring

* **runner:** share idle retirement selection capture ([#50190](https://github.com/okou-ai/okou/issues/50190)) ([ff4a0b1](https://github.com/okou-ai/okou/commit/ff4a0b1645ea0da4d198534e007e1d36e231ffad))

## [0.18.27](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.26...runner-lifecycle-v0.18.27) (2026-11-23)

## [0.18.26](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.25...runner-lifecycle-v0.18.26) (2026-11-23)

## [0.18.25](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.24...runner-lifecycle-v0.18.25) (2026-11-23)


### Refactoring

* **runner:** share idle grant backing validation ([#50109](https://github.com/okou-ai/okou/issues/50109)) ([8983f6d](https://github.com/okou-ai/okou/commit/8983f6d56a3a61a4bbe930a1d27a5988f45c2dce))

## [0.18.24](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.23...runner-lifecycle-v0.18.24) (2026-11-22)

## [0.18.23](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.22...runner-lifecycle-v0.18.23) (2026-11-22)

## [0.18.22](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.21...runner-lifecycle-v0.18.22) (2026-11-21)

## [0.18.21](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.20...runner-lifecycle-v0.18.21) (2026-11-21)

## [0.18.20](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.19...runner-lifecycle-v0.18.20) (2026-11-21)

## [0.18.19](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.18...runner-lifecycle-v0.18.19) (2026-11-21)

## [0.18.18](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.17...runner-lifecycle-v0.18.18) (2026-11-20)

## [0.18.17](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.16...runner-lifecycle-v0.18.17) (2026-11-20)

## [0.18.16](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.15...runner-lifecycle-v0.18.16) (2026-11-20)

## [0.18.15](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.14...runner-lifecycle-v0.18.15) (2026-11-20)

## [0.18.14](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.13...runner-lifecycle-v0.18.14) (2026-11-20)

## [0.18.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.12...runner-lifecycle-v0.18.13) (2026-11-20)

## [0.18.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.11...runner-lifecycle-v0.18.12) (2026-11-20)

## [0.18.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.10...runner-lifecycle-v0.18.11) (2026-11-19)


### Refactoring

* **runner:** unify home image preparation ([#49131](https://github.com/okou-ai/okou/issues/49131)) ([e831cb1](https://github.com/okou-ai/okou/commit/e831cb18e971db5b85ed819460d282d632c62c21))

## [0.18.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.9...runner-lifecycle-v0.18.10) (2026-11-19)

## [0.18.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.8...runner-lifecycle-v0.18.9) (2026-11-19)


### Bug Fixes

* **runner:** defer preferred dispatch on home checkout contention ([#48947](https://github.com/okou-ai/okou/issues/48947)) ([1e9c38b](https://github.com/okou-ai/okou/commit/1e9c38ba98266756be0ffd55f1ed09b1ef816b59))

## [0.18.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.7...runner-lifecycle-v0.18.8) (2026-11-19)

## [0.18.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.6...runner-lifecycle-v0.18.7) (2026-11-19)

## [0.18.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.5...runner-lifecycle-v0.18.6) (2026-11-19)

## [0.18.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.4...runner-lifecycle-v0.18.5) (2026-11-19)

## [0.18.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.3...runner-lifecycle-v0.18.4) (2026-11-18)

## [0.18.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.2...runner-lifecycle-v0.18.3) (2026-11-18)


### Refactoring

* **rust:** use typed directory entry operations ([#48730](https://github.com/okou-ai/okou/issues/48730)) ([5856c31](https://github.com/okou-ai/okou/commit/5856c31954cc37ce63770f5747a02b3da7c8676d))

## [0.18.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.1...runner-lifecycle-v0.18.2) (2026-11-18)

## [0.18.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.18.0...runner-lifecycle-v0.18.1) (2026-11-18)

## [0.18.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.125...runner-lifecycle-v0.18.0) (2026-11-18)


### Features

* **runner:** attribute home lifecycle and entry-lock latency ([#48623](https://github.com/okou-ai/okou/issues/48623)) ([4ddc9c7](https://github.com/okou-ai/okou/commit/4ddc9c76a7d6d9e4d0b0055d5c84cfe6c562f593))

## [0.17.125](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.124...runner-lifecycle-v0.17.125) (2026-11-18)

## [0.17.124](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.123...runner-lifecycle-v0.17.124) (2026-11-18)

## [0.17.123](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.122...runner-lifecycle-v0.17.123) (2026-11-18)


### Refactoring

* delegate filesystem capacity queries to typed apis ([#48537](https://github.com/okou-ai/okou/issues/48537)) ([485baf9](https://github.com/okou-ai/okou/commit/485baf98d0291be3d9b70ca3aa11021d5facfc1a))

## [0.17.122](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.121...runner-lifecycle-v0.17.122) (2026-11-18)

## [0.17.121](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.120...runner-lifecycle-v0.17.121) (2026-11-18)

## [0.17.120](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.119...runner-lifecycle-v0.17.120) (2026-11-17)


### Performance Improvements

* **runner:** stop idle parking after local drain ([#48404](https://github.com/okou-ai/okou/issues/48404)) ([ffb675d](https://github.com/okou-ai/okou/commit/ffb675d9c3427d2ab8fd90bb4a68c0d34ce85137))

## [0.17.119](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.118...runner-lifecycle-v0.17.119) (2026-11-17)

## [0.17.118](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.117...runner-lifecycle-v0.17.118) (2026-11-17)

## [0.17.117](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.116...runner-lifecycle-v0.17.117) (2026-11-17)

## [0.17.116](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.115...runner-lifecycle-v0.17.116) (2026-11-17)

## [0.17.115](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.114...runner-lifecycle-v0.17.115) (2026-11-17)

## [0.17.114](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.113...runner-lifecycle-v0.17.114) (2026-11-17)

## [0.17.113](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.112...runner-lifecycle-v0.17.113) (2026-11-17)

## [0.17.112](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.111...runner-lifecycle-v0.17.112) (2026-11-16)

## [0.17.111](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.110...runner-lifecycle-v0.17.111) (2026-11-16)

## [0.17.110](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.109...runner-lifecycle-v0.17.110) (2026-11-16)

## [0.17.109](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.108...runner-lifecycle-v0.17.109) (2026-11-16)

## [0.17.108](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.107...runner-lifecycle-v0.17.108) (2026-11-16)

## [0.17.107](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.106...runner-lifecycle-v0.17.107) (2026-11-16)

## [0.17.106](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.105...runner-lifecycle-v0.17.106) (2026-11-16)


### Refactoring

* **runner:** share home image cache resource initialization ([#47652](https://github.com/okou-ai/okou/issues/47652)) ([4bcd17c](https://github.com/okou-ai/okou/commit/4bcd17cbd84624dfb1a7335754cf12ea24a17357))

## [0.17.105](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.104...runner-lifecycle-v0.17.105) (2026-11-15)


### Refactoring

* **runner-lifecycle:** centralize captured backing identity ([#47318](https://github.com/okou-ai/okou/issues/47318)) ([0afea18](https://github.com/okou-ai/okou/commit/0afea185ec3b1a7f96133e433811837c04106ea8))
* **runner:** finish native execution model cleanup ([#47328](https://github.com/okou-ai/okou/issues/47328)) ([d4f131f](https://github.com/okou-ai/okou/commit/d4f131fab3253a843b49afaf4589afa043c8ce13))

## [0.17.104](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.103...runner-lifecycle-v0.17.104) (2026-11-14)

## [0.17.103](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.102...runner-lifecycle-v0.17.103) (2026-11-14)

## [0.17.102](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.101...runner-lifecycle-v0.17.102) (2026-11-14)

## [0.17.101](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.100...runner-lifecycle-v0.17.101) (2026-11-14)


### Refactoring

* **runner:** retire legacy run acquisition clients ([#47100](https://github.com/okou-ai/okou/issues/47100)) ([a9904bc](https://github.com/okou-ai/okou/commit/a9904bc0c2405516d10168768e09a410f10541eb))

## [0.17.100](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.99...runner-lifecycle-v0.17.100) (2026-11-13)

## [0.17.99](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.98...runner-lifecycle-v0.17.99) (2026-11-13)

## [0.17.98](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.97...runner-lifecycle-v0.17.98) (2026-11-13)

## [0.17.97](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.96...runner-lifecycle-v0.17.97) (2026-11-13)

## [0.17.96](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.95...runner-lifecycle-v0.17.96) (2026-11-12)

## [0.17.95](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.94...runner-lifecycle-v0.17.95) (2026-11-12)

## [0.17.94](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.93...runner-lifecycle-v0.17.94) (2026-11-12)


### Performance Improvements

* **runner-lifecycle:** select overflowing home inventory incrementally ([#46758](https://github.com/okou-ai/okou/issues/46758)) ([f795567](https://github.com/okou-ai/okou/commit/f795567e99f0873e118904647772f3936d62fbfd))

## [0.17.93](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.92...runner-lifecycle-v0.17.93) (2026-11-11)

## [0.17.92](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.91...runner-lifecycle-v0.17.92) (2026-11-11)

## [0.17.91](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.90...runner-lifecycle-v0.17.91) (2026-11-11)

## [0.17.90](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.89...runner-lifecycle-v0.17.90) (2026-11-11)

## [0.17.89](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.88...runner-lifecycle-v0.17.89) (2026-11-11)

## [0.17.88](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.87...runner-lifecycle-v0.17.88) (2026-11-10)

## [0.17.87](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.86...runner-lifecycle-v0.17.87) (2026-11-10)

## [0.17.86](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.85...runner-lifecycle-v0.17.86) (2026-11-10)

## [0.17.85](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.84...runner-lifecycle-v0.17.85) (2026-11-10)

## [0.17.84](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.83...runner-lifecycle-v0.17.84) (2026-11-09)

## [0.17.83](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.82...runner-lifecycle-v0.17.83) (2026-11-09)

## [0.17.82](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.81...runner-lifecycle-v0.17.82) (2026-11-09)

## [0.17.81](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.80...runner-lifecycle-v0.17.81) (2026-11-09)

## [0.17.80](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.79...runner-lifecycle-v0.17.80) (2026-11-08)

## [0.17.79](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.78...runner-lifecycle-v0.17.79) (2026-11-07)

## [0.17.78](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.77...runner-lifecycle-v0.17.78) (2026-11-07)


### Refactoring

* **runner-lifecycle:** share post-read memory observation gates ([#45838](https://github.com/okou-ai/okou/issues/45838)) ([21af541](https://github.com/okou-ai/okou/commit/21af541e251ff57ac93535d3e97e1103a3cf30bd))

## [0.17.77](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.76...runner-lifecycle-v0.17.77) (2026-11-07)


### Performance Improvements

* **runner:** reduce periodic heartbeats with immediate state reports ([#45825](https://github.com/okou-ai/okou/issues/45825)) ([8c64e5a](https://github.com/okou-ai/okou/commit/8c64e5aa6693a52afaa219b4a3ad51e368a17029))

## [0.17.76](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.75...runner-lifecycle-v0.17.76) (2026-11-07)

## [0.17.75](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.74...runner-lifecycle-v0.17.75) (2026-11-06)


### Refactoring

* **rust:** centralize the guest timezone name contract ([#45757](https://github.com/okou-ai/okou/issues/45757)) ([42118c3](https://github.com/okou-ai/okou/commit/42118c395c62650600d4eb3e41e841876510eb75))

## [0.17.74](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.73...runner-lifecycle-v0.17.74) (2026-11-06)

## [0.17.73](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.72...runner-lifecycle-v0.17.73) (2026-11-06)


### Bug Fixes

* **runner:** confirm required status behind retained writes ([#45717](https://github.com/okou-ai/okou/issues/45717)) ([8df8a63](https://github.com/okou-ai/okou/commit/8df8a6389a31a5b60c792e9e6625c8ffc091c3d8))

## [0.17.72](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.71...runner-lifecycle-v0.17.72) (2026-11-06)

## [0.17.71](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.70...runner-lifecycle-v0.17.71) (2026-11-06)

## [0.17.70](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.69...runner-lifecycle-v0.17.70) (2026-11-06)


### Refactoring

* **test-support:** share borrowed tracing event lookup ([#45595](https://github.com/okou-ai/okou/issues/45595)) ([762d9f0](https://github.com/okou-ai/okou/commit/762d9f09b639963f58a5af7188fbdf3c6c0746f9))

## [0.17.69](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.68...runner-lifecycle-v0.17.69) (2026-11-06)

## [0.17.68](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.67...runner-lifecycle-v0.17.68) (2026-11-05)

## [0.17.67](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.66...runner-lifecycle-v0.17.67) (2026-11-05)

## [0.17.66](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.65...runner-lifecycle-v0.17.66) (2026-11-05)


### Refactoring

* **test-support:** centralize asynchronous tracing capture policies ([#45412](https://github.com/okou-ai/okou/issues/45412)) ([754c972](https://github.com/okou-ai/okou/commit/754c9729deefd62bfa5efdb7eba12a551773526a))

## [0.17.65](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.64...runner-lifecycle-v0.17.65) (2026-11-05)

## [0.17.64](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.63...runner-lifecycle-v0.17.64) (2026-11-05)

## [0.17.63](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.62...runner-lifecycle-v0.17.63) (2026-11-04)


### Bug Fixes

* **runner:** reject expired home publication admission ([#45231](https://github.com/okou-ai/okou/issues/45231)) ([3c0b9d6](https://github.com/okou-ai/okou/commit/3c0b9d6d7374879061b91676c5b03e2cf19aab5c))


### Refactoring

* **runner:** retire standalone guarded idle retirement ([#45218](https://github.com/okou-ai/okou/issues/45218)) ([cddb246](https://github.com/okou-ai/okou/commit/cddb246515bb61986958c13a1877820a53515bbe))

## [0.17.62](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.61...runner-lifecycle-v0.17.62) (2026-11-04)

## [0.17.61](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.60...runner-lifecycle-v0.17.61) (2026-11-04)

## [0.17.60](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.59...runner-lifecycle-v0.17.60) (2026-11-04)

## [0.17.59](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.58...runner-lifecycle-v0.17.59) (2026-11-03)

## [0.17.58](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.57...runner-lifecycle-v0.17.58) (2026-11-03)

## [0.17.57](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.56...runner-lifecycle-v0.17.57) (2026-11-03)


### Bug Fixes

* **runner:** use fixed home image disk watermarks ([#44905](https://github.com/okou-ai/okou/issues/44905)) ([36900c4](https://github.com/okou-ai/okou/commit/36900c44f1540184327ebbf803a6a01f3f3f8f28))

## [0.17.56](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.55...runner-lifecycle-v0.17.56) (2026-11-03)

## [0.17.55](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.54...runner-lifecycle-v0.17.55) (2026-11-03)

## [0.17.54](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.53...runner-lifecycle-v0.17.54) (2026-11-02)

## [0.17.53](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.52...runner-lifecycle-v0.17.53) (2026-11-02)

## [0.17.52](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.51...runner-lifecycle-v0.17.52) (2026-11-02)

## [0.17.51](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.50...runner-lifecycle-v0.17.51) (2026-11-02)

## [0.17.50](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.49...runner-lifecycle-v0.17.50) (2026-11-01)


### Refactoring

* **rust:** consolidate remaining test modules ([#44510](https://github.com/okou-ai/okou/issues/44510)) ([118202f](https://github.com/okou-ai/okou/commit/118202f39eea0d0872205d09a1ef19f90882fad9))

## [0.17.49](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.48...runner-lifecycle-v0.17.49) (2026-11-01)

## [0.17.48](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.47...runner-lifecycle-v0.17.48) (2026-11-01)

## [0.17.47](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.46...runner-lifecycle-v0.17.47) (2026-10-31)

## [0.17.46](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.45...runner-lifecycle-v0.17.46) (2026-10-31)

## [0.17.45](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.44...runner-lifecycle-v0.17.45) (2026-10-31)

## [0.17.44](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.43...runner-lifecycle-v0.17.44) (2026-10-31)

## [0.17.43](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.42...runner-lifecycle-v0.17.43) (2026-10-31)

## [0.17.42](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.41...runner-lifecycle-v0.17.42) (2026-10-30)

## [0.17.41](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.40...runner-lifecycle-v0.17.41) (2026-10-30)

## [0.17.40](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.39...runner-lifecycle-v0.17.40) (2026-10-30)

## [0.17.39](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.38...runner-lifecycle-v0.17.39) (2026-10-30)

## [0.17.38](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.37...runner-lifecycle-v0.17.38) (2026-10-30)

## [0.17.37](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.36...runner-lifecycle-v0.17.37) (2026-10-30)

## [0.17.36](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.35...runner-lifecycle-v0.17.36) (2026-10-30)

## [0.17.35](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.34...runner-lifecycle-v0.17.35) (2026-10-30)

## [0.17.34](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.33...runner-lifecycle-v0.17.34) (2026-10-29)


### Performance Improvements

* **runner-lifecycle:** skip counts for unseen cache groups ([#43912](https://github.com/okou-ai/okou/issues/43912)) ([1a149d7](https://github.com/okou-ai/okou/commit/1a149d708b009ec9e40fc3f5c9a1eddb3617232a))

## [0.17.33](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.32...runner-lifecycle-v0.17.33) (2026-10-29)

## [0.17.32](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.31...runner-lifecycle-v0.17.32) (2026-10-29)


### Bug Fixes

* **runner:** unify predecessor home discovery and bounded routing ([#43655](https://github.com/okou-ai/okou/issues/43655)) ([2c512a7](https://github.com/okou-ai/okou/commit/2c512a7542a0adbf22d72e278dc8acdd52a10a6c))

## [0.17.31](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.30...runner-lifecycle-v0.17.31) (2026-10-28)

## [0.17.30](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.29...runner-lifecycle-v0.17.30) (2026-10-28)

## [0.17.29](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.28...runner-lifecycle-v0.17.29) (2026-10-27)

## [0.17.28](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.27...runner-lifecycle-v0.17.28) (2026-10-27)


### Performance Improvements

* **runner:** retain up to 4096 home caches ([#43450](https://github.com/okou-ai/okou/issues/43450)) ([a8acf68](https://github.com/okou-ai/okou/commit/a8acf680771ab83fdb7882311ccee1d497dc9493))

## [0.17.27](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.26...runner-lifecycle-v0.17.27) (2026-10-27)

## [0.17.26](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.25...runner-lifecycle-v0.17.26) (2026-10-27)

## [0.17.25](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.24...runner-lifecycle-v0.17.25) (2026-10-27)


### Bug Fixes

* **runner:** remove snapshot memory prefetch ([#43220](https://github.com/okou-ai/okou/issues/43220)) ([9da4c0b](https://github.com/okou-ai/okou/commit/9da4c0b2ef35464a1be4bdb1ea9cb897da14cf3d))
* **rust:** enforce workspace production lint checks ([#43218](https://github.com/okou-ai/okou/issues/43218)) ([7354c6e](https://github.com/okou-ai/okou/commit/7354c6eab0a5165a144156606a32449862fa10be))

## [0.17.24](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.23...runner-lifecycle-v0.17.24) (2026-10-26)

## [0.17.23](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.22...runner-lifecycle-v0.17.23) (2026-10-26)

## [0.17.22](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.21...runner-lifecycle-v0.17.22) (2026-10-26)

## [0.17.21](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.20...runner-lifecycle-v0.17.21) (2026-10-26)

## [0.17.20](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.19...runner-lifecycle-v0.17.20) (2026-10-26)

## [0.17.19](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.18...runner-lifecycle-v0.17.19) (2026-10-25)

## [0.17.18](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.17...runner-lifecycle-v0.17.18) (2026-10-25)

## [0.17.17](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.16...runner-lifecycle-v0.17.17) (2026-10-25)

## [0.17.16](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.15...runner-lifecycle-v0.17.16) (2026-10-24)

## [0.17.15](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.14...runner-lifecycle-v0.17.15) (2026-10-24)

## [0.17.14](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.13...runner-lifecycle-v0.17.14) (2026-10-23)

## [0.17.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.12...runner-lifecycle-v0.17.13) (2026-10-23)

## [0.17.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.11...runner-lifecycle-v0.17.12) (2026-10-23)

## [0.17.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.10...runner-lifecycle-v0.17.11) (2026-10-23)


### Bug Fixes

* **runner:** enforce startup snapshot prefetch byte bounds ([#42547](https://github.com/okou-ai/okou/issues/42547)) ([548c30d](https://github.com/okou-ai/okou/commit/548c30d3250002c541681ed33cd305e0a066ab4c))

## [0.17.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.9...runner-lifecycle-v0.17.10) (2026-10-23)

## [0.17.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.8...runner-lifecycle-v0.17.9) (2026-10-23)

## [0.17.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.7...runner-lifecycle-v0.17.8) (2026-10-23)

## [0.17.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.6...runner-lifecycle-v0.17.7) (2026-10-23)


### Bug Fixes

* **runner:** start snapshot warming under supervised ownership ([#42430](https://github.com/okou-ai/okou/issues/42430)) ([9eeb785](https://github.com/okou-ai/okou/commit/9eeb785fc508e7948a905b645e39c8a1cb3a4ddc))

## [0.17.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.5...runner-lifecycle-v0.17.6) (2026-10-23)

## [0.17.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.4...runner-lifecycle-v0.17.5) (2026-10-22)


### Bug Fixes

* **runner-lifecycle:** clarify unconfirmed status publication ([#42282](https://github.com/okou-ai/okou/issues/42282)) ([ab41e91](https://github.com/okou-ai/okou/commit/ab41e915050921f65f97edbf7c26c3ee50a30ea0))
* **runner:** recover disk-full startup through blank and cold ([#42289](https://github.com/okou-ai/okou/issues/42289)) ([b7a350a](https://github.com/okou-ai/okou/commit/b7a350adb56582cb54d7dfcbc22ec34a224bd162))

## [0.17.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.3...runner-lifecycle-v0.17.4) (2026-10-22)

## [0.17.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.2...runner-lifecycle-v0.17.3) (2026-10-21)


### Refactoring

* **runner:** retire scheduling history generation identity ([#41998](https://github.com/okou-ai/okou/issues/41998)) ([39dbd2a](https://github.com/okou-ai/okou/commit/39dbd2a10242e3e1d9241d8b81c034258f10f842))

## [0.17.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.1...runner-lifecycle-v0.17.2) (2026-10-21)


### Bug Fixes

* **runner:** hand off reusable non-success predecessors with home custody ([#42000](https://github.com/okou-ai/okou/issues/42000)) ([cd921b9](https://github.com/okou-ai/okou/commit/cd921b9542b8d9ffc50fe934a2a1cc6e156ba530))

## [0.17.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.17.0...runner-lifecycle-v0.17.1) (2026-10-21)

## [0.17.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.16.2...runner-lifecycle-v0.17.0) (2026-10-20)


### Features

* **runner:** track resource producers and prepare source matching ([#41900](https://github.com/okou-ai/okou/issues/41900)) ([f762cad](https://github.com/okou-ai/okou/commit/f762cada760922b815c9ad6d32012be39c5a3c08))

## [0.16.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.16.1...runner-lifecycle-v0.16.2) (2026-10-20)

## [0.16.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.16.0...runner-lifecycle-v0.16.1) (2026-10-20)


### Bug Fixes

* **sandbox-firecracker:** retain cancelled unpark custody for terminal saving ([#41740](https://github.com/okou-ai/okou/issues/41740)) ([ddff750](https://github.com/okou-ai/okou/commit/ddff750f5d38696968d518958294b742d22286ad))


### Refactoring

* retire sandbox file debugging stack ([#41808](https://github.com/okou-ai/okou/issues/41808)) ([430cb92](https://github.com/okou-ai/okou/commit/430cb92b5431e1554d0a1dceed6d9cfb27762921))

## [0.16.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.13...runner-lifecycle-v0.16.0) (2026-10-20)


### Features

* **runner:** prepare owned peer home waits and hostname heartbeats ([#41747](https://github.com/okou-ai/okou/issues/41747)) ([61c7678](https://github.com/okou-ai/okou/commit/61c7678ee8630a0e3f15ec314eadbf4058bb4e54))

## [0.15.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.12...runner-lifecycle-v0.15.13) (2026-10-20)

## [0.15.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.11...runner-lifecycle-v0.15.12) (2026-10-20)

## [0.15.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.10...runner-lifecycle-v0.15.11) (2026-10-19)


### Bug Fixes

* **runner:** retain failed prefetch bytes with shared accounting ([#41418](https://github.com/okou-ai/okou/issues/41418)) ([48074f0](https://github.com/okou-ai/okou/commit/48074f0c2b51cfe2203438550c957860428cc9a0))
* **runner:** reuse finalizing cancelled and failed predecessors ([#41492](https://github.com/okou-ai/okou/issues/41492)) ([204439c](https://github.com/okou-ai/okou/commit/204439c4147e9e1f68860ac0ba1000d6d7b4dd3b))


### Refactoring

* **rust:** retire the home-cache capacity compatibility flock ([#41437](https://github.com/okou-ai/okou/issues/41437)) ([d23a9b4](https://github.com/okou-ai/okou/commit/d23a9b4f9a8cea2ce4f0250e3ec068a1d829cbcd))

## [0.15.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.9...runner-lifecycle-v0.15.10) (2026-10-19)


### Refactoring

* **runner:** share the foreground home reclamation deadline ([#41384](https://github.com/okou-ai/okou/issues/41384)) ([b7ccae0](https://github.com/okou-ai/okou/commit/b7ccae0fad7398bdf66fbad6b994bc1602a11f2e))


### Performance Improvements

* **runner:** defer home cache allocation scans until victim selection ([#41363](https://github.com/okou-ai/okou/issues/41363)) ([8773071](https://github.com/okou-ai/okou/commit/8773071b1f117bbfe3700611f60333f3d76990fe))

## [0.15.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.8...runner-lifecycle-v0.15.9) (2026-10-19)

## [0.15.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.7...runner-lifecycle-v0.15.8) (2026-10-19)


### Refactoring

* **runtime:** remove retired session conversation code ([#41218](https://github.com/okou-ai/okou/issues/41218)) ([b88a27d](https://github.com/okou-ai/okou/commit/b88a27dd3bc4df3a11e4e8953547d9170421e804))

## [0.15.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.6...runner-lifecycle-v0.15.7) (2026-10-19)

## [0.15.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.5...runner-lifecycle-v0.15.6) (2026-10-17)


### Bug Fixes

* **runner:** admit claims using reclaimable parked capacity ([#40942](https://github.com/okou-ai/okou/issues/40942)) ([4be79e5](https://github.com/okou-ai/okou/commit/4be79e5a74bdc54d26efe2ebb301f86054076f11))

## [0.15.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.4...runner-lifecycle-v0.15.5) (2026-10-17)

## [0.15.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.3...runner-lifecycle-v0.15.4) (2026-10-17)


### Performance Improvements

* **runner:** publish independent home cache entries concurrently ([#40750](https://github.com/okou-ai/okou/issues/40750)) ([a184cdc](https://github.com/okou-ai/okou/commit/a184cdca83dda487a92c2f7e1f6f921e3115179d))

## [0.15.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.2...runner-lifecycle-v0.15.3) (2026-10-17)

## [0.15.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.1...runner-lifecycle-v0.15.2) (2026-10-16)

## [0.15.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.15.0...runner-lifecycle-v0.15.1) (2026-10-16)


### Bug Fixes

* **runner:** stop background home cache gc during drain ([#40721](https://github.com/okou-ai/okou/issues/40721)) ([f32f299](https://github.com/okou-ai/okou/commit/f32f2993681e4b7074b7789ce3cc5f4e0ac373dd))


### Refactoring

* **runner-lifecycle:** share home drive helper result interpretation ([#40717](https://github.com/okou-ai/okou/issues/40717)) ([2132ff6](https://github.com/okou-ai/okou/commit/2132ff6fd345b4dd219f449139616b2c30604113))

## [0.15.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.10...runner-lifecycle-v0.15.0) (2026-10-16)


### Features

* **runner:** retain home cache by filesystem pressure ([#40658](https://github.com/okou-ai/okou/issues/40658)) ([713e66c](https://github.com/okou-ai/okou/commit/713e66cc7d558d4626834ea5186cfa0f2517e207))

## [0.14.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.9...runner-lifecycle-v0.14.10) (2026-10-16)


### Refactoring

* **runner-lifecycle:** encode status write polling commitment ([#40616](https://github.com/okou-ai/okou/issues/40616)) ([e751390](https://github.com/okou-ai/okou/commit/e751390e11af9e8d514e6d54b7446e41de52ae7c))

## [0.14.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.8...runner-lifecycle-v0.14.9) (2026-10-16)


### Performance Improvements

* **runner:** reconcile home inventory by cache key ([#40537](https://github.com/okou-ai/okou/issues/40537)) ([48f5e09](https://github.com/okou-ai/okou/commit/48f5e09b52fcd10baaabf949d797c67837f651d3))

## [0.14.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.7...runner-lifecycle-v0.14.8) (2026-10-16)

## [0.14.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.6...runner-lifecycle-v0.14.7) (2026-10-16)


### Bug Fixes

* **runner:** preserve unused home cache until seed handoff ([#40467](https://github.com/okou-ai/okou/issues/40467)) ([3af329d](https://github.com/okou-ai/okou/commit/3af329d2001560a53ec2525e6c4cc9e9c375c6ae))

## [0.14.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.5...runner-lifecycle-v0.14.6) (2026-10-15)

## [0.14.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.4...runner-lifecycle-v0.14.5) (2026-10-15)


### Bug Fixes

* **runner:** reclaim old home images for pending publications ([#40361](https://github.com/okou-ai/okou/issues/40361)) ([72f82c9](https://github.com/okou-ai/okou/commit/72f82c98205c582d6d972fc2b19ba9567b663405))

## [0.14.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.3...runner-lifecycle-v0.14.4) (2026-10-15)


### Bug Fixes

* **runner:** queue stopped home publications before capacity contention ([#40318](https://github.com/okou-ai/okou/issues/40318)) ([103516f](https://github.com/okou-ai/okou/commit/103516f314a06dcac0895a01b4e52845d22010e9))

## [0.14.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.2...runner-lifecycle-v0.14.3) (2026-10-15)

## [0.14.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.1...runner-lifecycle-v0.14.2) (2026-10-15)


### Refactoring

* **runner:** consolidate home reuse observations ([#40207](https://github.com/okou-ai/okou/issues/40207)) ([2511826](https://github.com/okou-ai/okou/commit/25118260fc61ef6317a98dda0194b0fb9a11f5fa))

## [0.14.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.14.0...runner-lifecycle-v0.14.1) (2026-10-15)

## [0.14.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.13.0...runner-lifecycle-v0.14.0) (2026-10-15)


### Features

* **runner:** record cache routing and inventory outcomes ([#40171](https://github.com/okou-ai/okou/issues/40171)) ([8d94f8f](https://github.com/okou-ai/okou/commit/8d94f8f0b601173b3fe6cb5431f48cb916959226))

## [0.13.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.6...runner-lifecycle-v0.13.0) (2026-10-15)


### Features

* **runner:** record home outcomes through sandbox operations ([#40086](https://github.com/okou-ai/okou/issues/40086)) ([4118750](https://github.com/okou-ai/okou/commit/4118750fb48f30654288719da44c30ae8dc08a68))

## [0.12.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.5...runner-lifecycle-v0.12.6) (2026-10-14)

## [0.12.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.4...runner-lifecycle-v0.12.5) (2026-10-14)

## [0.12.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.3...runner-lifecycle-v0.12.4) (2026-10-14)

## [0.12.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.2...runner-lifecycle-v0.12.3) (2026-10-14)

## [0.12.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.1...runner-lifecycle-v0.12.2) (2026-10-14)

## [0.12.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.12.0...runner-lifecycle-v0.12.1) (2026-10-14)

## [0.12.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.11.3...runner-lifecycle-v0.12.0) (2026-10-13)


### Features

* **runner:** guard pressure-aware blank preparation ([#39714](https://github.com/okou-ai/okou/issues/39714)) ([222a737](https://github.com/okou-ai/okou/commit/222a7379600a80b09cdd55de123be6ebc81745e4))

## [0.11.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.11.2...runner-lifecycle-v0.11.3) (2026-10-13)

## [0.11.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.11.1...runner-lifecycle-v0.11.2) (2026-10-13)


### Performance Improvements

* **runner:** keep home cache checkout responsive under disk pressure ([#39686](https://github.com/okou-ai/okou/issues/39686)) ([fd23875](https://github.com/okou-ai/okou/commit/fd23875657a8480aa01b7bd6af22da60d5d7a26d))

## [0.11.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.11.0...runner-lifecycle-v0.11.1) (2026-10-13)

## [0.11.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.10.1...runner-lifecycle-v0.11.0) (2026-10-13)


### Features

* **runner:** own pressure-gated snapshot prefetch ([#39624](https://github.com/okou-ai/okou/issues/39624)) ([d4eb35a](https://github.com/okou-ai/okou/commit/d4eb35a53cf3859cc2702cded172449c1fbc3f2c))


### Documentation

* **rust:** correct finalizing handoff provider-callback contract ([#39593](https://github.com/okou-ai/okou/issues/39593)) ([9c46b10](https://github.com/okou-ai/okou/commit/9c46b10835470e6b7eac19dea705a162cd453244))


### Performance Improvements

* **runner:** retry transient home cache publication contention ([#39602](https://github.com/okou-ai/okou/issues/39602)) ([7c35423](https://github.com/okou-ai/okou/commit/7c35423142ce6b0446cf84d1ecd81a503fcbcfaa))

## [0.10.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.10.0...runner-lifecycle-v0.10.1) (2026-10-13)


### Bug Fixes

* **runner:** retain required pool saving custody ([#39468](https://github.com/okou-ai/okou/issues/39468)) ([596aa18](https://github.com/okou-ai/okou/commit/596aa189a2baf22192a1574dc07d001bcf5c7853))

## [0.10.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.9.3...runner-lifecycle-v0.10.0) (2026-10-12)


### Features

* **runner:** execute independent guarded idle pressure waves ([#39407](https://github.com/okou-ai/okou/issues/39407)) ([5db6f8c](https://github.com/okou-ai/okou/commit/5db6f8cd8ed61ac7e2552bac808806c67ecea4e9))


### Refactoring

* **runner:** decouple home cache gc from reuse policy ([#39342](https://github.com/okou-ai/okou/issues/39342)) ([0e02bd3](https://github.com/okou-ai/okou/commit/0e02bd379af7442901426a0175007a6bbca61e23))


### Performance Improvements

* **runner:** address home caches independently of rootfs ([#39421](https://github.com/okou-ai/okou/issues/39421)) ([01c57b8](https://github.com/okou-ai/okou/commit/01c57b82a8fd464599460502ae2fd012909792e9))

## [0.9.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.9.2...runner-lifecycle-v0.9.3) (2026-10-12)

## [0.9.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.9.1...runner-lifecycle-v0.9.2) (2026-10-12)

## [0.9.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.9.0...runner-lifecycle-v0.9.1) (2026-10-12)

## [0.9.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.8.0...runner-lifecycle-v0.9.0) (2026-10-12)


### Features

* **runner:** retain guarded speculative activation rollback owners ([#39102](https://github.com/okou-ai/okou/issues/39102)) ([98bc4ab](https://github.com/okou-ai/okou/commit/98bc4abcf887e228c96bfa519de0af71286fc3b0))

## [0.8.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.7.0...runner-lifecycle-v0.8.0) (2026-10-12)


### Features

* **runner:** retain guarded ordinary activation cleanup owners ([#39073](https://github.com/okou-ai/okou/issues/39073)) ([9d380c4](https://github.com/okou-ai/okou/commit/9d380c4e66d449bc99663447dac4aca71e1e5547))

## [0.7.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.6.0...runner-lifecycle-v0.7.0) (2026-10-11)


### Features

* **runner:** guard pool replacement and aged conversion ([#39020](https://github.com/okou-ai/okou/issues/39020)) ([cf992ee](https://github.com/okou-ai/okou/commit/cf992ee7d799e1aa6a2c40e0d79f2da15a218812))


### Performance Improvements

* **runner-lifecycle:** decouple storage fingerprint contracts ([#39056](https://github.com/okou-ai/okou/issues/39056)) ([24f6151](https://github.com/okou-ai/okou/commit/24f61511de54a9e5c8c06391344cf67d897b51bd))

## [0.6.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.5.0...runner-lifecycle-v0.6.0) (2026-10-11)


### Features

* **runner:** add one-use ticket wss admission ([#37114](https://github.com/okou-ai/okou/issues/37114)) ([0eece1f](https://github.com/okou-ai/okou/commit/0eece1f399b9e1b357fa1b3c1b4a6d0699d21088))
* **runner:** admit fenced pool retirement before detach ([#38853](https://github.com/okou-ai/okou/issues/38853)) ([3a314cc](https://github.com/okou-ai/okou/commit/3a314cc4ebbf508aea4a9f2c4ae4f5be7d3d3618))
* **runner:** complete home cache disk visibility ([#38775](https://github.com/okou-ai/okou/issues/38775)) ([30c5539](https://github.com/okou-ai/okou/commit/30c5539999b0a90dfb693f0cc92c2cd29e6882d2))
* **runner:** guard captured idle retirement batches ([#38909](https://github.com/okou-ai/okou/issues/38909)) ([fd104c1](https://github.com/okou-ai/okou/commit/fd104c1aa7a59f32c234f007338be49f21e47036))
* **runner:** guard logical idle substitution ([#39001](https://github.com/okou-ai/okou/issues/39001)) ([31aee7e](https://github.com/okou-ai/okou/commit/31aee7e614d11f2fed54e5cb42078fedb5aa0670))
* **runner:** own guarded idle terminal phases ([#38823](https://github.com/okou-ai/okou/issues/38823)) ([909af6b](https://github.com/okou-ai/okou/commit/909af6b56aa1e45ac6d2ddef1ab7e2d4c7a99771))


### Bug Fixes

* **runner:** retain accepted idle cleanup through caller cancellation ([#38770](https://github.com/okou-ai/okou/issues/38770)) ([5feb5d6](https://github.com/okou-ai/okou/commit/5feb5d66c39f43d06d05c6f087c54bd6c4e8e658))


### Performance Improvements

* **ci:** exclude audited test modules from runner binary inputs ([#38755](https://github.com/okou-ai/okou/issues/38755)) ([6ca9649](https://github.com/okou-ai/okou/commit/6ca96493c23cbe8d983a0bab2d237900258f57b0))

## [0.5.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.4.0...runner-lifecycle-v0.5.0) (2026-10-10)


### Features

* **runner:** bound host pressure recovery and idle selection ([#38709](https://github.com/okou-ai/okou/issues/38709)) ([6249c11](https://github.com/okou-ai/okou/commit/6249c11bb1b9ba8e2f2deb03771b5084fc209abf))


### Refactoring

* name native history and pi memory publications explicitly ([#38679](https://github.com/okou-ai/okou/issues/38679)) ([e5b1d4e](https://github.com/okou-ai/okou/commit/e5b1d4ed7bd2f8b54e01352e762e1f9eec5c3a39))

## [0.4.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.3.0...runner-lifecycle-v0.4.0) (2026-10-10)


### Features

* **runner:** coordinate process-local memory operations ([#38572](https://github.com/okou-ai/okou/issues/38572)) ([3cd1a24](https://github.com/okou-ai/okou/commit/3cd1a241d1461a7497b5c5d36ee0a2ac47a521e2))

## [0.3.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.2.2...runner-lifecycle-v0.3.0) (2026-10-10)


### Features

* **runner:** retain home images with verified history ([#38498](https://github.com/okou-ai/okou/issues/38498)) ([8b100e4](https://github.com/okou-ai/okou/commit/8b100e433e5933242c418dbfe1c1f3efd15a9b87))

## [0.2.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.2.1...runner-lifecycle-v0.2.2) (2026-10-10)

## [0.2.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.2.0...runner-lifecycle-v0.2.1) (2026-10-10)

## [0.2.0](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.42...runner-lifecycle-v0.2.0) (2026-10-10)


### Features

* **runner:** add passive host memory observation and calibration ([#38370](https://github.com/okou-ai/okou/issues/38370)) ([851e18c](https://github.com/okou-ai/okou/commit/851e18cbe272e59863a06cb3193c3c4e92891c1a))

## [0.1.42](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.41...runner-lifecycle-v0.1.42) (2026-10-09)

## [0.1.41](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.40...runner-lifecycle-v0.1.41) (2026-10-09)

## [0.1.40](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.39...runner-lifecycle-v0.1.40) (2026-10-09)

## [0.1.39](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.38...runner-lifecycle-v0.1.39) (2026-10-09)


### Bug Fixes

* **runner:** reconcile retained state and scrub terminal private files ([#38153](https://github.com/okou-ai/okou/issues/38153)) ([9824493](https://github.com/okou-ai/okou/commit/9824493f88b89ad219b243438d635e6cd085514b))

## [0.1.38](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.37...runner-lifecycle-v0.1.38) (2026-10-09)

## [0.1.37](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.36...runner-lifecycle-v0.1.37) (2026-10-08)

## [0.1.36](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.35...runner-lifecycle-v0.1.36) (2026-10-08)

## [0.1.35](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.34...runner-lifecycle-v0.1.35) (2026-10-08)

## [0.1.34](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.33...runner-lifecycle-v0.1.34) (2026-10-08)


### Performance Improvements

* **runner:** keep routine cache scans off the capacity lock ([#37952](https://github.com/okou-ai/okou/issues/37952)) ([f53d1e8](https://github.com/okou-ai/okou/commit/f53d1e8ea334ecc4414489a8d9471673557090a1))

## [0.1.33](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.32...runner-lifecycle-v0.1.33) (2026-10-07)

## [0.1.32](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.31...runner-lifecycle-v0.1.32) (2026-10-07)

## [0.1.31](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.30...runner-lifecycle-v0.1.31) (2026-10-07)

## [0.1.30](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.29...runner-lifecycle-v0.1.30) (2026-10-04)

## [0.1.29](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.28...runner-lifecycle-v0.1.29) (2026-10-02)

## [0.1.28](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.27...runner-lifecycle-v0.1.28) (2026-10-01)

## [0.1.27](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.26...runner-lifecycle-v0.1.27) (2026-10-01)

## [0.1.26](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.25...runner-lifecycle-v0.1.26) (2026-09-30)

## [0.1.25](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.24...runner-lifecycle-v0.1.25) (2026-09-30)

## [0.1.24](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.23...runner-lifecycle-v0.1.24) (2026-09-30)

## [0.1.23](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.22...runner-lifecycle-v0.1.23) (2026-09-30)

## [0.1.22](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.21...runner-lifecycle-v0.1.22) (2026-09-30)

## [0.1.21](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.20...runner-lifecycle-v0.1.21) (2026-09-29)

## [0.1.20](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.19...runner-lifecycle-v0.1.20) (2026-09-29)

## [0.1.19](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.18...runner-lifecycle-v0.1.19) (2026-09-28)

## [0.1.18](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.17...runner-lifecycle-v0.1.18) (2026-09-28)

## [0.1.17](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.16...runner-lifecycle-v0.1.17) (2026-09-28)

## [0.1.16](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.15...runner-lifecycle-v0.1.16) (2026-09-28)

## [0.1.15](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.14...runner-lifecycle-v0.1.15) (2026-09-27)

## [0.1.14](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.13...runner-lifecycle-v0.1.14) (2026-09-26)

## [0.1.13](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.12...runner-lifecycle-v0.1.13) (2026-09-25)

## [0.1.12](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.11...runner-lifecycle-v0.1.12) (2026-09-25)


### Bug Fixes

* retain runner affinity for active predecessor producers ([#36866](https://github.com/okou-ai/okou/issues/36866)) ([d90ba1e](https://github.com/okou-ai/okou/commit/d90ba1e7d4a7bc36c2c5f1abf168c1b1e83e657a))

## [0.1.11](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.10...runner-lifecycle-v0.1.11) (2026-09-25)

## [0.1.10](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.9...runner-lifecycle-v0.1.10) (2026-09-25)

## [0.1.9](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.8...runner-lifecycle-v0.1.9) (2026-09-24)

## [0.1.8](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.7...runner-lifecycle-v0.1.8) (2026-09-24)


### Refactoring

* **runner:** move heartbeat orchestration into supervisor ([#36588](https://github.com/okou-ai/okou/issues/36588)) ([ad07eb7](https://github.com/okou-ai/okou/commit/ad07eb72e7a1d5de3b3c308337f572262ce1b138))

## [0.1.7](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.6...runner-lifecycle-v0.1.7) (2026-09-24)


### Documentation

* **runner:** clarify status timeout publication ([#36583](https://github.com/okou-ai/okou/issues/36583)) ([b0270b2](https://github.com/okou-ai/okou/commit/b0270b2f5e139a7339d7324a0c0330f0bb3bffd9))

## [0.1.6](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.5...runner-lifecycle-v0.1.6) (2026-09-24)


### Refactoring

* **runner:** move workspace cache snapshot into lifecycle ([#36558](https://github.com/okou-ai/okou/issues/36558)) ([327da7a](https://github.com/okou-ai/okou/commit/327da7ace47d1671ae0abf5b68238486953e6d6e))

## [0.1.5](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.4...runner-lifecycle-v0.1.5) (2026-09-24)


### Refactoring

* **runner:** move active-run handoff into lifecycle ([#36536](https://github.com/okou-ai/okou/issues/36536)) ([4e2a495](https://github.com/okou-ai/okou/commit/4e2a495027225aa1ff6ea29404113ef95b478b57))

## [0.1.4](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.3...runner-lifecycle-v0.1.4) (2026-09-24)


### Refactoring

* **runner:** move host control and prefetch to owner crates ([#36501](https://github.com/okou-ai/okou/issues/36501)) ([f7428ab](https://github.com/okou-ai/okou/commit/f7428aba43e5c5025458c923696c4c5ae6d9b540))

## [0.1.3](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.2...runner-lifecycle-v0.1.3) (2026-09-23)

## [0.1.2](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.1...runner-lifecycle-v0.1.2) (2026-09-23)


### Refactoring

* **runner-lifecycle:** keep cache lock state private ([#36393](https://github.com/okou-ai/okou/issues/36393)) ([98fb88c](https://github.com/okou-ai/okou/commit/98fb88cd2ef228578ed36b7c4f6cbe35d207cb7d))

## [0.1.1](https://github.com/okou-ai/okou/compare/runner-lifecycle-v0.1.0...runner-lifecycle-v0.1.1) (2026-09-23)


### Refactoring

* **runner:** extract runner-lifecycle crate ([#36367](https://github.com/okou-ai/okou/issues/36367)) ([8723701](https://github.com/okou-ai/okou/commit/8723701a50a0b0c17b4486412cbecf89b914dda1))
