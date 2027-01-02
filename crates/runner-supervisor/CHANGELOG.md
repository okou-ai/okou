# Changelog

## [0.39.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.16...runner-supervisor-v0.39.17) (2027-01-02)

## [0.39.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.15...runner-supervisor-v0.39.16) (2027-01-02)

## [0.39.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.14...runner-supervisor-v0.39.15) (2027-01-02)

## [0.39.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.13...runner-supervisor-v0.39.14) (2027-01-01)

## [0.39.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.12...runner-supervisor-v0.39.13) (2027-01-01)

## [0.39.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.11...runner-supervisor-v0.39.12) (2026-12-31)

## [0.39.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.10...runner-supervisor-v0.39.11) (2026-12-31)

## [0.39.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.9...runner-supervisor-v0.39.10) (2026-12-31)

## [0.39.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.8...runner-supervisor-v0.39.9) (2026-12-30)

## [0.39.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.7...runner-supervisor-v0.39.8) (2026-12-30)


### Bug Fixes

* **runner,api:** prevent stale parked sandboxes and caches from skipping a completed turn ([#61325](https://github.com/okou-ai/okou/issues/61325)) ([c8bbc4c](https://github.com/okou-ai/okou/commit/c8bbc4c8801c48d684caa888c6e163e7f965271a))

## [0.39.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.6...runner-supervisor-v0.39.7) (2026-12-29)


### Bug Fixes

* **runner:** preserve home continuity across rolling upgrades ([#61128](https://github.com/okou-ai/okou/issues/61128)) ([f9e2608](https://github.com/okou-ai/okou/commit/f9e260803bd695c8d37a55e986cc3ded3284ed1a))

## [0.39.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.5...runner-supervisor-v0.39.6) (2026-12-29)


### Refactoring

* **api:** retire the runner group realtime token endpoint ([#60861](https://github.com/okou-ai/okou/issues/60861)) ([114f3ac](https://github.com/okou-ai/okou/commit/114f3ac37fef8409866d7aa157ff20be0d837327))

## [0.39.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.4...runner-supervisor-v0.39.5) (2026-12-29)

## [0.39.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.3...runner-supervisor-v0.39.4) (2026-12-29)

## [0.39.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.2...runner-supervisor-v0.39.3) (2026-12-29)


### Refactoring

* **runner:** retire the ably group control subscription ([#60758](https://github.com/okou-ai/okou/issues/60758)) ([c2ed21c](https://github.com/okou-ai/okou/commit/c2ed21cc4fcab3875706513ccea7ac8d51b03e3e))

## [0.39.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.1...runner-supervisor-v0.39.2) (2026-12-28)


### Bug Fixes

* **api:** batch runner control over http and recover missed input notifications ([#60645](https://github.com/okou-ai/okou/issues/60645)) ([e35ed72](https://github.com/okou-ai/okou/commit/e35ed72590e2ba7f28e344c4ad361edd9005e8d5))

## [0.39.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.39.0...runner-supervisor-v0.39.1) (2026-12-28)


### Bug Fixes

* **runner:** preserve home handoffs and distinguish session backup failures ([#60486](https://github.com/okou-ai/okou/issues/60486)) ([0be1d78](https://github.com/okou-ai/okou/commit/0be1d7871fed80b2acc6614ad6fb8f8c8acb45f9))

## [0.39.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.38.4...runner-supervisor-v0.39.0) (2026-12-28)


### Features

* **runner:** accept batched run control requests over http ([#60513](https://github.com/okou-ai/okou/issues/60513)) ([a5aff6e](https://github.com/okou-ai/okou/commit/a5aff6e21ebb277e29b2c11a9d67e3df3620db20))

## [0.38.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.38.3...runner-supervisor-v0.38.4) (2026-12-28)

## [0.38.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.38.2...runner-supervisor-v0.38.3) (2026-12-28)

## [0.38.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.38.1...runner-supervisor-v0.38.2) (2026-12-25)


### Bug Fixes

* **runner:** preserve guest failure diagnostics off home and align terminal logs ([#59669](https://github.com/okou-ai/okou/issues/59669)) ([a637d1f](https://github.com/okou-ai/okou/commit/a637d1f79b641711c700048cd35bc234c704d9a7))

## [0.38.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.38.0...runner-supervisor-v0.38.1) (2026-12-25)

## [0.38.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.10...runner-supervisor-v0.38.0) (2026-12-24)


### Features

* **runner:** record and upload network details only for debug runs ([#59458](https://github.com/okou-ai/okou/issues/59458)) ([3c14bf8](https://github.com/okou-ai/okou/commit/3c14bf803f9fcd7f27e6f276c9112740323bd665))

## [0.37.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.9...runner-supervisor-v0.37.10) (2026-12-24)

## [0.37.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.8...runner-supervisor-v0.37.9) (2026-12-24)

## [0.37.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.7...runner-supervisor-v0.37.8) (2026-12-24)


### Bug Fixes

* **runner:** log missing home cache storage fingerprints at info ([#59135](https://github.com/okou-ai/okou/issues/59135)) ([1402ca1](https://github.com/okou-ai/okou/commit/1402ca162042a23ef4bfc73d2a610b8ebdffa54e))

## [0.37.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.6...runner-supervisor-v0.37.7) (2026-12-23)

## [0.37.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.5...runner-supervisor-v0.37.6) (2026-12-23)

## [0.37.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.4...runner-supervisor-v0.37.5) (2026-12-23)

## [0.37.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.3...runner-supervisor-v0.37.4) (2026-12-23)

## [0.37.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.2...runner-supervisor-v0.37.3) (2026-12-22)


### Bug Fixes

* **runner:** hand off home when a direct successor arrives before finalization ([#58683](https://github.com/okou-ai/okou/issues/58683)) ([35cf0f6](https://github.com/okou-ai/okou/commit/35cf0f60ba8fb5d581da6d53b1b1bc3eec61f7fc))

## [0.37.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.1...runner-supervisor-v0.37.2) (2026-12-22)


### Performance Improvements

* **runner:** reclaim temporary shared memory files before sandbox reuse ([#58451](https://github.com/okou-ai/okou/issues/58451)) ([35b1e38](https://github.com/okou-ai/okou/commit/35b1e386d560f99a016be6c119d9f5eed68921df))

## [0.37.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.37.0...runner-supervisor-v0.37.1) (2026-12-22)


### Bug Fixes

* **runner:** preserve sandbox dns and confirmed agent oom failure reasons ([#58423](https://github.com/okou-ai/okou/issues/58423)) ([e3850b6](https://github.com/okou-ai/okou/commit/e3850b68f289813fabbea1a7502673ca9043056f)) [#58416](https://github.com/okou-ai/okou/issues/58416)

## [0.37.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.36.4...runner-supervisor-v0.37.0) (2026-12-22)


### Features

* **runner:** stage sessions on home eviction and upload asynchronously ([#58075](https://github.com/okou-ai/okou/issues/58075)) ([85d4f8e](https://github.com/okou-ai/okou/commit/85d4f8e115b47114932850e4ea211bda32da9349))

## [0.36.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.36.3...runner-supervisor-v0.36.4) (2026-12-22)


### Bug Fixes

* **runner:** report expected balloon retention once at info ([#58337](https://github.com/okou-ai/okou/issues/58337)) ([ab5fbf5](https://github.com/okou-ai/okou/commit/ab5fbf52dee336a1e8926b84a155935b14072fc0))
* **runner:** summarize missing storage fingerprints once per home cache scan ([#58293](https://github.com/okou-ai/okou/issues/58293)) ([6606815](https://github.com/okou-ai/okou/commit/66068157302a814eaecce15e6b67800bb0783221))

## [0.36.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.36.2...runner-supervisor-v0.36.3) (2026-12-21)

## [0.36.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.36.1...runner-supervisor-v0.36.2) (2026-12-21)


### Bug Fixes

* **runner:** report control heartbeat failures on run completion ([#58129](https://github.com/okou-ai/okou/issues/58129)) ([8bc00e1](https://github.com/okou-ai/okou/commit/8bc00e119d8bd7bf851d60492b507cd08f9e33e3))

## [0.36.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.36.0...runner-supervisor-v0.36.1) (2026-12-21)

## [0.36.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.12...runner-supervisor-v0.36.0) (2026-12-20)


### Features

* **runner:** restore the previous session in a fresh guest after local reuse misses ([#57998](https://github.com/okou-ai/okou/issues/57998)) ([cfa43e5](https://github.com/okou-ai/okou/commit/cfa43e5f8e08c591248425673d04e647f5532181))

## [0.35.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.11...runner-supervisor-v0.35.12) (2026-12-20)

## [0.35.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.10...runner-supervisor-v0.35.11) (2026-12-20)

## [0.35.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.9...runner-supervisor-v0.35.10) (2026-12-20)

## [0.35.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.8...runner-supervisor-v0.35.9) (2026-12-20)

## [0.35.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.7...runner-supervisor-v0.35.8) (2026-12-20)


### Refactoring

* **runner:** retire startup template mounts ([#57875](https://github.com/okou-ai/okou/issues/57875)) ([af97cf4](https://github.com/okou-ai/okou/commit/af97cf49bb11b021e84d9dda68a16e32c9c92a76))

## [0.35.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.6...runner-supervisor-v0.35.7) (2026-12-19)


### Refactoring

* **runner:** send dispatch timings to axiom and remove the legacy telemetry webhook ([#57813](https://github.com/okou-ai/okou/issues/57813)) ([bea99cd](https://github.com/okou-ai/okou/commit/bea99cdc155f06db9cb9d10f79393942671d6343))

## [0.35.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.5...runner-supervisor-v0.35.6) (2026-12-19)


### Performance Improvements

* **runner:** deliver guest and runner telemetry directly to axiom ([#57792](https://github.com/okou-ai/okou/issues/57792)) ([5716c0c](https://github.com/okou-ai/okou/commit/5716c0c47eeeb119f6572c2333a6e5fb75fc9409))

## [0.35.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.4...runner-supervisor-v0.35.5) (2026-12-18)

## [0.35.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.3...runner-supervisor-v0.35.4) (2026-12-18)

## [0.35.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.2...runner-supervisor-v0.35.3) (2026-12-18)

## [0.35.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.1...runner-supervisor-v0.35.2) (2026-12-17)

## [0.35.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.35.0...runner-supervisor-v0.35.1) (2026-12-17)

## [0.35.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.11...runner-supervisor-v0.35.0) (2026-12-17)


### Features

* **runner:** recover the current session when the guest home stays full ([#57196](https://github.com/okou-ai/okou/issues/57196)) ([cd07a2b](https://github.com/okou-ai/okou/commit/cd07a2b5c59af83b9b55d7d82aaf208937cf1d3f))

## [0.34.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.10...runner-supervisor-v0.34.11) (2026-12-17)


### Refactoring

* **runner:** write slim home cache metadata and remove legacy fields ([#57187](https://github.com/okou-ai/okou/issues/57187)) ([53f404f](https://github.com/okou-ai/okou/commit/53f404fc454206459bf229baf82df50e751d35d9))

## [0.34.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.9...runner-supervisor-v0.34.10) (2026-12-16)


### Refactoring

* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))

## [0.34.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.8...runner-supervisor-v0.34.9) (2026-12-16)


### Refactoring

* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))

## [0.34.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.7...runner-supervisor-v0.34.8) (2026-12-16)

## [0.34.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.6...runner-supervisor-v0.34.7) (2026-12-16)

## [0.34.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.5...runner-supervisor-v0.34.6) (2026-12-16)


### Refactoring

* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))

## [0.34.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.4...runner-supervisor-v0.34.5) (2026-12-16)

## [0.34.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.3...runner-supervisor-v0.34.4) (2026-12-16)

## [0.34.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.2...runner-supervisor-v0.34.3) (2026-12-16)

## [0.34.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.1...runner-supervisor-v0.34.2) (2026-12-15)

## [0.34.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.34.0...runner-supervisor-v0.34.1) (2026-12-15)

## [0.34.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.24...runner-supervisor-v0.34.0) (2026-12-15)


### Features

* collect codex quota and plan in the running sandbox ([#56281](https://github.com/okou-ai/okou/issues/56281)) ([0c7d3c7](https://github.com/okou-ai/okou/commit/0c7d3c78bb08cfa6ae9509993aa8cca7848d85d6))

## [0.33.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.23...runner-supervisor-v0.33.24) (2026-12-15)

## [0.33.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.22...runner-supervisor-v0.33.23) (2026-12-15)


### Bug Fixes

* **antigravity:** classify unknown model rejections and retain bounded failure evidence ([#56510](https://github.com/okou-ai/okou/issues/56510)) ([49d66ee](https://github.com/okou-ai/okou/commit/49d66ee7cf9edb3d0301143916769a25c1f2e604))

## [0.33.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.21...runner-supervisor-v0.33.22) (2026-12-15)

## [0.33.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.20...runner-supervisor-v0.33.21) (2026-12-15)


### Bug Fixes

* classify antigravity account verification failures ([#56381](https://github.com/okou-ai/okou/issues/56381)) ([8096cdd](https://github.com/okou-ai/okou/commit/8096cdd5c8b246bc6c6b133e1b509220c906eff7))

## [0.33.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.19...runner-supervisor-v0.33.20) (2026-12-14)

## [0.33.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.18...runner-supervisor-v0.33.19) (2026-12-14)

## [0.33.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.17...runner-supervisor-v0.33.18) (2026-12-14)

## [0.33.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.16...runner-supervisor-v0.33.17) (2026-12-14)

## [0.33.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.15...runner-supervisor-v0.33.16) (2026-12-13)

## [0.33.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.14...runner-supervisor-v0.33.15) (2026-12-13)

## [0.33.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.13...runner-supervisor-v0.33.14) (2026-12-13)

## [0.33.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.12...runner-supervisor-v0.33.13) (2026-12-13)

## [0.33.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.11...runner-supervisor-v0.33.12) (2026-12-13)

## [0.33.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.10...runner-supervisor-v0.33.11) (2026-12-13)

## [0.33.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.9...runner-supervisor-v0.33.10) (2026-12-13)

## [0.33.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.8...runner-supervisor-v0.33.9) (2026-12-13)

## [0.33.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.7...runner-supervisor-v0.33.8) (2026-12-12)

## [0.33.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.6...runner-supervisor-v0.33.7) (2026-12-12)

## [0.33.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.5...runner-supervisor-v0.33.6) (2026-12-11)

## [0.33.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.4...runner-supervisor-v0.33.5) (2026-12-11)


### Bug Fixes

* **runner:** wait for local home image reclamation ([#55719](https://github.com/okou-ai/okou/issues/55719)) ([4290e18](https://github.com/okou-ai/okou/commit/4290e18cab467c5ac18962a31e436ecde67260da))

## [0.33.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.3...runner-supervisor-v0.33.4) (2026-12-11)

## [0.33.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.2...runner-supervisor-v0.33.3) (2026-12-11)

## [0.33.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.1...runner-supervisor-v0.33.2) (2026-12-11)

## [0.33.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.33.0...runner-supervisor-v0.33.1) (2026-12-11)


### Bug Fixes

* **runner:** gate ephemeral tasks on host memory ([#55651](https://github.com/okou-ai/okou/issues/55651)) ([9e24ea6](https://github.com/okou-ai/okou/commit/9e24ea6a6b7b5b4bfdceea3288974476571098e2))
* **runner:** recover from orphaned ephemeral sandboxes ([#55659](https://github.com/okou-ai/okou/issues/55659)) ([cc717a8](https://github.com/okou-ai/okou/commit/cc717a896e8cb638360dc9234e43c4bf708d33f7))

## [0.33.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.28...runner-supervisor-v0.33.0) (2026-12-11)


### Features

* **runner:** execute ephemeral sandbox tasks ([#55561](https://github.com/okou-ai/okou/issues/55561)) ([adee8a8](https://github.com/okou-ai/okou/commit/adee8a80a4ddfaafe13ad3d7f04869f3c7f9c633))

## [0.32.28](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.27...runner-supervisor-v0.32.28) (2026-12-10)

## [0.32.27](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.26...runner-supervisor-v0.32.27) (2026-12-10)

## [0.32.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.25...runner-supervisor-v0.32.26) (2026-12-10)

## [0.32.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.24...runner-supervisor-v0.32.25) (2026-12-10)

## [0.32.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.23...runner-supervisor-v0.32.24) (2026-12-10)

## [0.32.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.22...runner-supervisor-v0.32.23) (2026-12-10)

## [0.32.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.21...runner-supervisor-v0.32.22) (2026-12-09)

## [0.32.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.20...runner-supervisor-v0.32.21) (2026-12-09)

## [0.32.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.19...runner-supervisor-v0.32.20) (2026-12-09)

## [0.32.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.18...runner-supervisor-v0.32.19) (2026-12-09)

## [0.32.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.17...runner-supervisor-v0.32.18) (2026-12-09)

## [0.32.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.16...runner-supervisor-v0.32.17) (2026-12-08)


### Refactoring

* retire direct app state transfer and require desktop 0.61.0 ([#55113](https://github.com/okou-ai/okou/issues/55113)) ([81bab2d](https://github.com/okou-ai/okou/commit/81bab2df1f6d79bfe690063904061dd847292ee1))

## [0.32.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.15...runner-supervisor-v0.32.16) (2026-12-08)

## [0.32.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.14...runner-supervisor-v0.32.15) (2026-12-08)

## [0.32.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.13...runner-supervisor-v0.32.14) (2026-12-08)

## [0.32.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.12...runner-supervisor-v0.32.13) (2026-12-08)

## [0.32.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.11...runner-supervisor-v0.32.12) (2026-12-08)

## [0.32.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.10...runner-supervisor-v0.32.11) (2026-12-07)

## [0.32.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.9...runner-supervisor-v0.32.10) (2026-12-07)


### Refactoring

* **runner:** share control ingress routing and request framing ([#54874](https://github.com/okou-ai/okou/issues/54874)) ([468ad14](https://github.com/okou-ai/okou/commit/468ad14582d4b008a2c8c356da392722ca037e73))


### Performance Improvements

* **runner:** prewarm committed memory on peer runners ([#54832](https://github.com/okou-ai/okou/issues/54832)) ([cc9cc21](https://github.com/okou-ai/okou/commit/cc9cc21c51e38bedc1188afbbcc640b55c579afa))

## [0.32.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.8...runner-supervisor-v0.32.9) (2026-12-07)

## [0.32.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.7...runner-supervisor-v0.32.8) (2026-12-07)


### Performance Improvements

* **runner:** warm decoded cache during committed memory background fill ([#54825](https://github.com/okou-ai/okou/issues/54825)) ([c447c60](https://github.com/okou-ai/okou/commit/c447c60cee1d64a408ce70357068b94c55557feb))

## [0.32.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.6...runner-supervisor-v0.32.7) (2026-12-07)

## [0.32.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.5...runner-supervisor-v0.32.6) (2026-12-07)


### Bug Fixes

* **pi:** classify mid-stream connection drops as response_connection_lost ([#54782](https://github.com/okou-ai/okou/issues/54782)) ([7d6d8c7](https://github.com/okou-ai/okou/commit/7d6d8c79aeb9bb3df2580758443c1ad475f6f3ae)) [#54753](https://github.com/okou-ai/okou/issues/54753)

## [0.32.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.4...runner-supervisor-v0.32.5) (2026-12-07)

## [0.32.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.3...runner-supervisor-v0.32.4) (2026-12-07)


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))

## [0.32.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.2...runner-supervisor-v0.32.3) (2026-12-07)


### Refactoring

* **runner-supervisor:** share uncached ingress json responses ([#54709](https://github.com/okou-ai/okou/issues/54709)) ([c64dd5c](https://github.com/okou-ai/okou/commit/c64dd5cf090415abcf0c206a321c325b3ed95ef4)) [#54708](https://github.com/okou-ai/okou/issues/54708)

## [0.32.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.1...runner-supervisor-v0.32.2) (2026-12-06)

## [0.32.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.32.0...runner-supervisor-v0.32.1) (2026-12-06)

## [0.32.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.27...runner-supervisor-v0.32.0) (2026-12-06)


### Features

* report actual runner storage mounts in activity debug ([#54587](https://github.com/okou-ai/okou/issues/54587)) ([5298676](https://github.com/okou-ai/okou/commit/5298676a8619c4d502dc8af50aba2bb3ac65704b))

## [0.31.27](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.26...runner-supervisor-v0.31.27) (2026-12-06)


### Refactoring

* **runner-supervisor:** share the ingress heartbeat generation check ([#54482](https://github.com/okou-ai/okou/issues/54482)) ([2019ae3](https://github.com/okou-ai/okou/commit/2019ae31b079b1e049db3ded14ab8054a234be9a))


### Performance Improvements

* **runner:** inline warm storage archives across home, sandbox, and multi-batch starts ([#54430](https://github.com/okou-ai/okou/issues/54430)) ([0f35bc4](https://github.com/okou-ai/okou/commit/0f35bc4932c3230ced2e39e95b22445e8a16bb93))

## [0.31.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.25...runner-supervisor-v0.31.26) (2026-12-05)

## [0.31.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.24...runner-supervisor-v0.31.25) (2026-12-05)

## [0.31.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.23...runner-supervisor-v0.31.24) (2026-12-05)

## [0.31.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.22...runner-supervisor-v0.31.23) (2026-12-04)


### Refactoring

* **runner-supervisor:** share pre-executor failure reporting ([#54360](https://github.com/okou-ai/okou/issues/54360)) ([5878c57](https://github.com/okou-ai/okou/commit/5878c57ec946eb7d4b7919b6847ac88a5a3be2ff))

## [0.31.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.21...runner-supervisor-v0.31.22) (2026-12-04)

## [0.31.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.20...runner-supervisor-v0.31.21) (2026-12-04)

## [0.31.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.19...runner-supervisor-v0.31.20) (2026-12-04)

## [0.31.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.18...runner-supervisor-v0.31.19) (2026-12-03)

## [0.31.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.17...runner-supervisor-v0.31.18) (2026-12-03)

## [0.31.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.16...runner-supervisor-v0.31.17) (2026-12-03)

## [0.31.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.15...runner-supervisor-v0.31.16) (2026-12-03)

## [0.31.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.14...runner-supervisor-v0.31.15) (2026-12-03)

## [0.31.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.13...runner-supervisor-v0.31.14) (2026-12-03)

## [0.31.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.12...runner-supervisor-v0.31.13) (2026-12-03)

## [0.31.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.11...runner-supervisor-v0.31.12) (2026-12-03)


### Refactoring

* **runner:** require the run debug flag ([#53110](https://github.com/okou-ai/okou/issues/53110)) ([83be711](https://github.com/okou-ai/okou/commit/83be7110f987d34967677c3afefb0a1d3c6e0048))

## [0.31.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.10...runner-supervisor-v0.31.11) (2026-12-03)

## [0.31.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.9...runner-supervisor-v0.31.10) (2026-12-02)


### Refactoring

* **guest-contracts:** retire the claude zero-turn no-history failure class ([#53018](https://github.com/okou-ai/okou/issues/53018)) ([13f57b9](https://github.com/okou-ai/okou/commit/13f57b9ee5dc882c428bf0f4bc204069495e0e1b))
* **runner:** reuse the committed home cache projection in heartbeats ([#53022](https://github.com/okou-ai/okou/issues/53022)) ([417008e](https://github.com/okou-ai/okou/commit/417008ee982dbf91c4ad94a7271b2c3182c0f238))

## [0.31.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.8...runner-supervisor-v0.31.9) (2026-12-02)

## [0.31.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.7...runner-supervisor-v0.31.8) (2026-12-02)

## [0.31.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.6...runner-supervisor-v0.31.7) (2026-12-02)

## [0.31.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.5...runner-supervisor-v0.31.6) (2026-12-02)

## [0.31.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.4...runner-supervisor-v0.31.5) (2026-12-02)

## [0.31.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.3...runner-supervisor-v0.31.4) (2026-12-02)


### Bug Fixes

* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))

## [0.31.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.2...runner-supervisor-v0.31.3) (2026-12-02)

## [0.31.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.1...runner-supervisor-v0.31.2) (2026-12-02)


### Refactoring

* **rust:** retire obsolete event-delivery carry counters ([#52536](https://github.com/okou-ai/okou/issues/52536)) ([dd495c5](https://github.com/okou-ai/okou/commit/dd495c5f37c780e02288a2713ac7b71eaa97d3f4))

## [0.31.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.31.0...runner-supervisor-v0.31.1) (2026-12-01)


### Bug Fixes

* **runner:** decouple typing heartbeats and preserve activity summaries ([#52506](https://github.com/okou-ai/okou/issues/52506)) ([fda0d49](https://github.com/okou-ai/okou/commit/fda0d49f946ce20a39a2f02a092794abd9cebb75))

## [0.31.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.26...runner-supervisor-v0.31.0) (2026-12-01)


### Features

* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))

## [0.30.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.25...runner-supervisor-v0.30.26) (2026-12-01)

## [0.30.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.24...runner-supervisor-v0.30.25) (2026-12-01)

## [0.30.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.23...runner-supervisor-v0.30.24) (2026-12-01)

## [0.30.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.22...runner-supervisor-v0.30.23) (2026-12-01)

## [0.30.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.21...runner-supervisor-v0.30.22) (2026-12-01)


### Refactoring

* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))

## [0.30.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.20...runner-supervisor-v0.30.21) (2026-12-01)

## [0.30.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.19...runner-supervisor-v0.30.20) (2026-12-01)

## [0.30.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.18...runner-supervisor-v0.30.19) (2026-12-01)


### Refactoring

* **runner-supervisor:** retire completed maintenance handles centrally ([#52154](https://github.com/okou-ai/okou/issues/52154)) ([6492fa4](https://github.com/okou-ai/okou/commit/6492fa42597b92dc91444d00e03ee0000d26a20e))

## [0.30.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.17...runner-supervisor-v0.30.18) (2026-11-30)


### Bug Fixes

* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))

## [0.30.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.16...runner-supervisor-v0.30.17) (2026-11-30)

## [0.30.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.15...runner-supervisor-v0.30.16) (2026-11-30)

## [0.30.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.14...runner-supervisor-v0.30.15) (2026-11-30)

## [0.30.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.13...runner-supervisor-v0.30.14) (2026-11-30)

## [0.30.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.12...runner-supervisor-v0.30.13) (2026-11-30)

## [0.30.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.11...runner-supervisor-v0.30.12) (2026-11-30)

## [0.30.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.10...runner-supervisor-v0.30.11) (2026-11-30)

## [0.30.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.9...runner-supervisor-v0.30.10) (2026-11-30)

## [0.30.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.8...runner-supervisor-v0.30.9) (2026-11-30)

## [0.30.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.7...runner-supervisor-v0.30.8) (2026-11-30)

## [0.30.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.6...runner-supervisor-v0.30.7) (2026-11-29)

## [0.30.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.5...runner-supervisor-v0.30.6) (2026-11-29)

## [0.30.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.4...runner-supervisor-v0.30.5) (2026-11-29)

## [0.30.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.3...runner-supervisor-v0.30.4) (2026-11-28)

## [0.30.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.2...runner-supervisor-v0.30.3) (2026-11-28)

## [0.30.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.1...runner-supervisor-v0.30.2) (2026-11-28)

## [0.30.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.30.0...runner-supervisor-v0.30.1) (2026-11-28)

## [0.30.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.17...runner-supervisor-v0.30.0) (2026-11-28)


### Features

* **antigravity:** enable native acp session resume and native audio voice prompts ([#51626](https://github.com/okou-ai/okou/issues/51626)) ([2d8e12a](https://github.com/okou-ai/okou/commit/2d8e12a11218b0de9be7f18d2b8ed97aa5fcb483))

## [0.29.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.16...runner-supervisor-v0.29.17) (2026-11-27)

## [0.29.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.15...runner-supervisor-v0.29.16) (2026-11-27)

## [0.29.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.14...runner-supervisor-v0.29.15) (2026-11-27)

## [0.29.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.13...runner-supervisor-v0.29.14) (2026-11-27)

## [0.29.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.12...runner-supervisor-v0.29.13) (2026-11-27)

## [0.29.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.11...runner-supervisor-v0.29.12) (2026-11-27)

## [0.29.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.10...runner-supervisor-v0.29.11) (2026-11-27)

## [0.29.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.9...runner-supervisor-v0.29.10) (2026-11-27)

## [0.29.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.8...runner-supervisor-v0.29.9) (2026-11-27)

## [0.29.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.7...runner-supervisor-v0.29.8) (2026-11-27)

## [0.29.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.6...runner-supervisor-v0.29.7) (2026-11-26)


### Refactoring

* **runner:** retire legacy startup dispatch fields ([#51189](https://github.com/okou-ai/okou/issues/51189)) ([ae83fa7](https://github.com/okou-ai/okou/commit/ae83fa732618ccd8d0fa0d1bd3172c7c4c7ecd41))

## [0.29.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.5...runner-supervisor-v0.29.6) (2026-11-26)

## [0.29.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.4...runner-supervisor-v0.29.5) (2026-11-26)

## [0.29.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.3...runner-supervisor-v0.29.4) (2026-11-26)

## [0.29.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.2...runner-supervisor-v0.29.3) (2026-11-26)

## [0.29.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.1...runner-supervisor-v0.29.2) (2026-11-26)

## [0.29.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.29.0...runner-supervisor-v0.29.1) (2026-11-25)

## [0.29.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.17...runner-supervisor-v0.29.0) (2026-11-25)


### Features

* receive computer use app state on the assigned runner ([#50745](https://github.com/okou-ai/okou/issues/50745)) ([9977243](https://github.com/okou-ai/okou/commit/99772436210306fef0b462d019a9fe57d118ff81))

## [0.28.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.16...runner-supervisor-v0.28.17) (2026-11-25)


### Refactoring

* **runner-supervisor:** share idle-pool transfer cancellation cleanup ([#50680](https://github.com/okou-ai/okou/issues/50680)) ([048ac40](https://github.com/okou-ai/okou/commit/048ac40028ae5241b39a90688e354929c4b9cd34))

## [0.28.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.15...runner-supervisor-v0.28.16) (2026-11-24)


### Refactoring

* **runner-supervisor:** share post-create blank sandbox cleanup ([#50663](https://github.com/okou-ai/okou/issues/50663)) ([c8d3afc](https://github.com/okou-ai/okou/commit/c8d3afceac25a382518808d8d63234e0d9057a8b))

## [0.28.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.14...runner-supervisor-v0.28.15) (2026-11-24)

## [0.28.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.13...runner-supervisor-v0.28.14) (2026-11-24)

## [0.28.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.12...runner-supervisor-v0.28.13) (2026-11-24)

## [0.28.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.11...runner-supervisor-v0.28.12) (2026-11-24)

## [0.28.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.10...runner-supervisor-v0.28.11) (2026-11-24)

## [0.28.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.9...runner-supervisor-v0.28.10) (2026-11-24)


### Bug Fixes

* **runner:** reuse finalizing home for new native sessions ([#50441](https://github.com/okou-ai/okou/issues/50441)) ([7b1d40e](https://github.com/okou-ai/okou/commit/7b1d40ea54326a99bf2140381261f8e8cb301939))

## [0.28.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.8...runner-supervisor-v0.28.9) (2026-11-24)

## [0.28.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.7...runner-supervisor-v0.28.8) (2026-11-24)

## [0.28.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.6...runner-supervisor-v0.28.7) (2026-11-24)

## [0.28.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.5...runner-supervisor-v0.28.6) (2026-11-23)

## [0.28.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.4...runner-supervisor-v0.28.5) (2026-11-23)

## [0.28.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.3...runner-supervisor-v0.28.4) (2026-11-23)

## [0.28.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.2...runner-supervisor-v0.28.3) (2026-11-23)

## [0.28.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.1...runner-supervisor-v0.28.2) (2026-11-23)

## [0.28.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.28.0...runner-supervisor-v0.28.1) (2026-11-23)

## [0.28.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.21...runner-supervisor-v0.28.0) (2026-11-23)


### Features

* **runner:** accept gzip direct dispatch bodies ([#50128](https://github.com/okou-ai/okou/issues/50128)) ([dcb3ce1](https://github.com/okou-ai/okou/commit/dcb3ce10bce5c4d9e8f7c27586b5ccb876fcf290))

## [0.27.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.20...runner-supervisor-v0.27.21) (2026-11-23)


### Performance Improvements

* **runner:** prewarm committed memory archives ([#50072](https://github.com/okou-ai/okou/issues/50072)) ([9c7ce5a](https://github.com/okou-ai/okou/commit/9c7ce5ab35704edc606231b1976ab826fa8e4df3))

## [0.27.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.19...runner-supervisor-v0.27.20) (2026-11-23)

## [0.27.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.18...runner-supervisor-v0.27.19) (2026-11-23)


### Performance Improvements

* **runner:** measure dispatch body frame latency ([#50088](https://github.com/okou-ai/okou/issues/50088)) ([33b2a66](https://github.com/okou-ai/okou/commit/33b2a66c0f79129a3fe8e9940672014f3b2f826a))

## [0.27.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.17...runner-supervisor-v0.27.18) (2026-11-22)


### Refactoring

* migrate run telemetry and runner callbacks ([#50027](https://github.com/okou-ai/okou/issues/50027)) ([08dc352](https://github.com/okou-ai/okou/commit/08dc352da3fda206528eaddfef6bb60efcf68db6))
* **runner:** centralize parked sandbox home promotion reporting ([#50028](https://github.com/okou-ai/okou/issues/50028)) ([2ede205](https://github.com/okou-ai/okou/commit/2ede205688c57b847efcfb09ca01d7c5b360c2d2))

## [0.27.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.16...runner-supervisor-v0.27.17) (2026-11-22)

## [0.27.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.15...runner-supervisor-v0.27.16) (2026-11-22)

## [0.27.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.14...runner-supervisor-v0.27.15) (2026-11-22)

## [0.27.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.13...runner-supervisor-v0.27.14) (2026-11-21)

## [0.27.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.12...runner-supervisor-v0.27.13) (2026-11-21)

## [0.27.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.11...runner-supervisor-v0.27.12) (2026-11-21)

## [0.27.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.10...runner-supervisor-v0.27.11) (2026-11-21)

## [0.27.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.9...runner-supervisor-v0.27.10) (2026-11-21)

## [0.27.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.8...runner-supervisor-v0.27.9) (2026-11-21)

## [0.27.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.7...runner-supervisor-v0.27.8) (2026-11-20)


### Refactoring

* **runner-supervisor:** centralize job completion reconciliation ([#49624](https://github.com/okou-ai/okou/issues/49624)) ([6fefb5b](https://github.com/okou-ai/okou/commit/6fefb5b470f93082a235faef79cc2b07c60e05ae))

## [0.27.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.6...runner-supervisor-v0.27.7) (2026-11-20)


### Refactoring

* **runner:** retire optional execution package handling ([#49568](https://github.com/okou-ai/okou/issues/49568)) ([3ec3a12](https://github.com/okou-ai/okou/commit/3ec3a12f234394a2594d07852747fe45f1c08433))

## [0.27.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.5...runner-supervisor-v0.27.6) (2026-11-20)


### Bug Fixes

* **runner:** isolate optional package mount failures ([#49375](https://github.com/okou-ai/okou/issues/49375)) ([56468e0](https://github.com/okou-ai/okou/commit/56468e04dfb10c1adce08e41698106db41ec6bf3))

## [0.27.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.4...runner-supervisor-v0.27.5) (2026-11-20)

## [0.27.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.3...runner-supervisor-v0.27.4) (2026-11-20)

## [0.27.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.2...runner-supervisor-v0.27.3) (2026-11-20)

## [0.27.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.1...runner-supervisor-v0.27.2) (2026-11-20)

## [0.27.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.27.0...runner-supervisor-v0.27.1) (2026-11-20)

## [0.27.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.13...runner-supervisor-v0.27.0) (2026-11-20)


### Features

* **runner:** accept optionality on execution Skill bundles ([#49266](https://github.com/okou-ai/okou/issues/49266)) ([64bd508](https://github.com/okou-ai/okou/commit/64bd508da7156eac1672d135fdca8fe9437501ec))

## [0.26.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.12...runner-supervisor-v0.26.13) (2026-11-20)

## [0.26.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.11...runner-supervisor-v0.26.12) (2026-11-19)

## [0.26.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.10...runner-supervisor-v0.26.11) (2026-11-19)


### Refactoring

* **runner:** construct dispatch intake with its home probe ([#49123](https://github.com/okou-ai/okou/issues/49123)) ([3770610](https://github.com/okou-ai/okou/commit/3770610074d3e432ef0fe658109be10420c5fde6))

## [0.26.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.9...runner-supervisor-v0.26.10) (2026-11-19)


### Bug Fixes

* **runner:** enable direct dispatch before startup readiness ([#48996](https://github.com/okou-ai/okou/issues/48996)) ([ff43cc4](https://github.com/okou-ai/okou/commit/ff43cc42defc24c5c02511ec822a31f50ec8ae05))

## [0.26.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.8...runner-supervisor-v0.26.9) (2026-11-19)


### Bug Fixes

* **runner:** defer preferred dispatch on home checkout contention ([#48947](https://github.com/okou-ai/okou/issues/48947)) ([1e9c38b](https://github.com/okou-ai/okou/commit/1e9c38ba98266756be0ffd55f1ed09b1ef816b59))

## [0.26.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.7...runner-supervisor-v0.26.8) (2026-11-19)

## [0.26.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.6...runner-supervisor-v0.26.7) (2026-11-19)


### Bug Fixes

* **runner:** allow additional dispatch envelope fields ([#48869](https://github.com/okou-ai/okou/issues/48869)) ([debde7f](https://github.com/okou-ai/okou/commit/debde7f0cdde00c191deb4b9a512fc8f0e3c397f))

## [0.26.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.5...runner-supervisor-v0.26.6) (2026-11-19)

## [0.26.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.4...runner-supervisor-v0.26.5) (2026-11-19)

## [0.26.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.3...runner-supervisor-v0.26.4) (2026-11-18)

## [0.26.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.2...runner-supervisor-v0.26.3) (2026-11-18)


### Refactoring

* **firewall:** retire legacy resolver and envelope compatibility ([#48739](https://github.com/okou-ai/okou/issues/48739)) ([7dcd7ca](https://github.com/okou-ai/okou/commit/7dcd7cac45f2b26e253703533fc7f1097609c0f6))

## [0.26.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.1...runner-supervisor-v0.26.2) (2026-11-18)

## [0.26.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.26.0...runner-supervisor-v0.26.1) (2026-11-18)

## [0.26.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.29...runner-supervisor-v0.26.0) (2026-11-18)


### Features

* **runner:** attribute home lifecycle and entry-lock latency ([#48623](https://github.com/okou-ai/okou/issues/48623)) ([4ddc9c7](https://github.com/okou-ai/okou/commit/4ddc9c76a7d6d9e4d0b0055d5c84cfe6c562f593))

## [0.25.29](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.28...runner-supervisor-v0.25.29) (2026-11-18)

## [0.25.28](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.27...runner-supervisor-v0.25.28) (2026-11-18)


### Bug Fixes

* classify codex terminal failures and agent oom ([#48521](https://github.com/okou-ai/okou/issues/48521)) ([00075f2](https://github.com/okou-ai/okou/commit/00075f2f8a0d64e6aa8c3cecc8dc7bdc6cccde5f))

## [0.25.27](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.26...runner-supervisor-v0.25.27) (2026-11-18)

## [0.25.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.25...runner-supervisor-v0.25.26) (2026-11-18)

## [0.25.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.24...runner-supervisor-v0.25.25) (2026-11-18)

## [0.25.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.23...runner-supervisor-v0.25.24) (2026-11-17)


### Performance Improvements

* **runner:** stop idle parking after local drain ([#48404](https://github.com/okou-ai/okou/issues/48404)) ([ffb675d](https://github.com/okou-ai/okou/commit/ffb675d9c3427d2ab8fd90bb4a68c0d34ce85137))

## [0.25.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.22...runner-supervisor-v0.25.23) (2026-11-17)

## [0.25.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.21...runner-supervisor-v0.25.22) (2026-11-17)

## [0.25.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.20...runner-supervisor-v0.25.21) (2026-11-17)

## [0.25.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.19...runner-supervisor-v0.25.20) (2026-11-17)

## [0.25.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.18...runner-supervisor-v0.25.19) (2026-11-17)

## [0.25.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.17...runner-supervisor-v0.25.18) (2026-11-17)

## [0.25.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.16...runner-supervisor-v0.25.17) (2026-11-17)

## [0.25.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.15...runner-supervisor-v0.25.16) (2026-11-16)

## [0.25.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.14...runner-supervisor-v0.25.15) (2026-11-16)

## [0.25.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.13...runner-supervisor-v0.25.14) (2026-11-16)

## [0.25.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.12...runner-supervisor-v0.25.13) (2026-11-16)


### Refactoring

* prepare structured run failures and recovery ([#47749](https://github.com/okou-ai/okou/issues/47749)) ([fca7335](https://github.com/okou-ai/okou/commit/fca73354c6b5b0aa4f122e78947565b274323991))

## [0.25.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.11...runner-supervisor-v0.25.12) (2026-11-16)

## [0.25.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.10...runner-supervisor-v0.25.11) (2026-11-16)

## [0.25.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.9...runner-supervisor-v0.25.10) (2026-11-16)

## [0.25.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.8...runner-supervisor-v0.25.9) (2026-11-16)

## [0.25.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.7...runner-supervisor-v0.25.8) (2026-11-15)


### Refactoring

* **runner:** finish execution input and timing cleanup ([#47356](https://github.com/okou-ai/okou/issues/47356)) ([4b7190a](https://github.com/okou-ai/okou/commit/4b7190afbe6ae6571dbfcf6f122573891065937b))
* **runner:** finish native execution model cleanup ([#47328](https://github.com/okou-ai/okou/issues/47328)) ([d4f131f](https://github.com/okou-ai/okou/commit/d4f131fab3253a843b49afaf4589afa043c8ce13))
* **runner:** model direct execution without claim scaffolding ([#47235](https://github.com/okou-ai/okou/issues/47235)) ([8bf20fb](https://github.com/okou-ai/okou/commit/8bf20fb75b2788038d699332435a84e551660c49))
* **supervisor:** centralize diagnosed blank reservations ([#47420](https://github.com/okou-ai/okou/issues/47420)) ([8f0bd96](https://github.com/okou-ai/okou/commit/8f0bd96482c2575a920733cde8c95c10f3cffdfb))

## [0.25.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.6...runner-supervisor-v0.25.7) (2026-11-14)

## [0.25.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.5...runner-supervisor-v0.25.6) (2026-11-14)

## [0.25.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.4...runner-supervisor-v0.25.5) (2026-11-14)

## [0.25.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.3...runner-supervisor-v0.25.4) (2026-11-14)

## [0.25.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.2...runner-supervisor-v0.25.3) (2026-11-14)


### Bug Fixes

* **runner:** preserve sandbox and home reuse on direct dispatch ([#47101](https://github.com/okou-ai/okou/issues/47101)) ([abd8ffa](https://github.com/okou-ai/okou/commit/abd8ffa4ac9930964ae4844bd017991daa1138af))


### Refactoring

* **runner:** retire legacy run acquisition clients ([#47100](https://github.com/okou-ai/okou/issues/47100)) ([a9904bc](https://github.com/okou-ai/okou/commit/a9904bc0c2405516d10168768e09a410f10541eb))

## [0.25.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.1...runner-supervisor-v0.25.2) (2026-11-13)

## [0.25.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.25.0...runner-supervisor-v0.25.1) (2026-11-13)

## [0.25.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.24.3...runner-supervisor-v0.25.0) (2026-11-13)


### Features

* **api:** dispatch complete run inputs without queue persistence ([#46910](https://github.com/okou-ai/okou/issues/46910)) ([4862caf](https://github.com/okou-ai/okou/commit/4862caf28ec28fa86c88f0f66d8634a1598c6a06))

## [0.24.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.24.2...runner-supervisor-v0.24.3) (2026-11-13)

## [0.24.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.24.1...runner-supervisor-v0.24.2) (2026-11-13)

## [0.24.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.24.0...runner-supervisor-v0.24.1) (2026-11-13)

## [0.24.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.23.1...runner-supervisor-v0.24.0) (2026-11-12)


### Features

* **runner:** accept complete directly dispatched runs ([#46843](https://github.com/okou-ai/okou/issues/46843)) ([ccbdf64](https://github.com/okou-ai/okou/commit/ccbdf64b3739a83fa0132392db0ca943dcca0dfb))

## [0.23.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.23.0...runner-supervisor-v0.23.1) (2026-11-12)

## [0.23.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.19...runner-supervisor-v0.23.0) (2026-11-12)


### Features

* **runner:** restore caddy ingress with startup health validation ([#46655](https://github.com/okou-ai/okou/issues/46655)) ([d2c31a2](https://github.com/okou-ai/okou/commit/d2c31a2eed677380c6f3ecc6b3c15df490d5031b))


### Performance Improvements

* **runner-lifecycle:** select overflowing home inventory incrementally ([#46758](https://github.com/okou-ai/okou/issues/46758)) ([f795567](https://github.com/okou-ai/okou/commit/f795567e99f0873e118904647772f3936d62fbfd))

## [0.22.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.18...runner-supervisor-v0.22.19) (2026-11-12)

## [0.22.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.17...runner-supervisor-v0.22.18) (2026-11-12)

## [0.22.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.16...runner-supervisor-v0.22.17) (2026-11-11)

## [0.22.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.15...runner-supervisor-v0.22.16) (2026-11-11)

## [0.22.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.14...runner-supervisor-v0.22.15) (2026-11-11)


### Bug Fixes

* **runner:** log evidenced upstream model failures at info ([#46573](https://github.com/okou-ai/okou/issues/46573)) ([6838750](https://github.com/okou-ai/okou/commit/6838750e34ad428b8a0222e86a424366b2c53be5))

## [0.22.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.13...runner-supervisor-v0.22.14) (2026-11-11)

## [0.22.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.12...runner-supervisor-v0.22.13) (2026-11-11)

## [0.22.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.11...runner-supervisor-v0.22.12) (2026-11-11)

## [0.22.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.10...runner-supervisor-v0.22.11) (2026-11-11)

## [0.22.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.9...runner-supervisor-v0.22.10) (2026-11-10)

## [0.22.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.8...runner-supervisor-v0.22.9) (2026-11-10)

## [0.22.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.7...runner-supervisor-v0.22.8) (2026-11-10)

## [0.22.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.6...runner-supervisor-v0.22.7) (2026-11-10)

## [0.22.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.5...runner-supervisor-v0.22.6) (2026-11-10)

## [0.22.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.4...runner-supervisor-v0.22.5) (2026-11-10)

## [0.22.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.3...runner-supervisor-v0.22.4) (2026-11-09)

## [0.22.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.2...runner-supervisor-v0.22.3) (2026-11-09)

## [0.22.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.1...runner-supervisor-v0.22.2) (2026-11-09)

## [0.22.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.22.0...runner-supervisor-v0.22.1) (2026-11-09)


### Performance Improvements

* **runner:** combine prewarmed blanks with cached homes ([#45982](https://github.com/okou-ai/okou/issues/45982)) ([1f635c4](https://github.com/okou-ai/okou/commit/1f635c4ff9baa72a4203a727dde742058d8def9f))

## [0.22.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.53...runner-supervisor-v0.22.0) (2026-11-08)


### Features

* prepare template guidance bundle readers ([#45935](https://github.com/okou-ai/okou/issues/45935)) ([f7dce82](https://github.com/okou-ai/okou/commit/f7dce82c3f8feef4c1b1269552c69b839cfcf9c6))

## [0.21.53](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.52...runner-supervisor-v0.21.53) (2026-11-07)

## [0.21.52](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.51...runner-supervisor-v0.21.52) (2026-11-07)


### Refactoring

* **runner-lifecycle:** share post-read memory observation gates ([#45838](https://github.com/okou-ai/okou/issues/45838)) ([21af541](https://github.com/okou-ai/okou/commit/21af541e251ff57ac93535d3e97e1103a3cf30bd))

## [0.21.51](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.50...runner-supervisor-v0.21.51) (2026-11-07)


### Performance Improvements

* **runner:** reduce periodic heartbeats with immediate state reports ([#45825](https://github.com/okou-ai/okou/issues/45825)) ([8c64e5a](https://github.com/okou-ai/okou/commit/8c64e5aa6693a52afaa219b4a3ad51e368a17029))

## [0.21.50](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.49...runner-supervisor-v0.21.50) (2026-11-07)


### Refactoring

* **runner-supervisor:** share active-run status observers ([#45801](https://github.com/okou-ai/okou/issues/45801)) ([fda4b80](https://github.com/okou-ai/okou/commit/fda4b80752e3dde0e266043b18fdbf7814fae3cb))

## [0.21.49](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.48...runner-supervisor-v0.21.49) (2026-11-07)

## [0.21.48](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.47...runner-supervisor-v0.21.48) (2026-11-06)

## [0.21.47](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.46...runner-supervisor-v0.21.47) (2026-11-06)

## [0.21.46](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.45...runner-supervisor-v0.21.46) (2026-11-06)


### Bug Fixes

* **runner:** confirm required status behind retained writes ([#45717](https://github.com/okou-ai/okou/issues/45717)) ([8df8a63](https://github.com/okou-ai/okou/commit/8df8a6389a31a5b60c792e9e6625c8ffc091c3d8))

## [0.21.45](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.44...runner-supervisor-v0.21.45) (2026-11-06)


### Refactoring

* **rust:** share strict jsonl fixture parsing ([#45691](https://github.com/okou-ai/okou/issues/45691)) ([5ec5173](https://github.com/okou-ai/okou/commit/5ec5173b2fc232a0068877e4b36bde0b057f195e))

## [0.21.44](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.43...runner-supervisor-v0.21.44) (2026-11-06)

## [0.21.43](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.42...runner-supervisor-v0.21.43) (2026-11-06)

## [0.21.42](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.41...runner-supervisor-v0.21.42) (2026-11-06)


### Refactoring

* **test-support:** share borrowed tracing event lookup ([#45595](https://github.com/okou-ai/okou/issues/45595)) ([762d9f0](https://github.com/okou-ai/okou/commit/762d9f09b639963f58a5af7188fbdf3c6c0746f9))

## [0.21.41](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.40...runner-supervisor-v0.21.41) (2026-11-06)

## [0.21.40](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.39...runner-supervisor-v0.21.40) (2026-11-05)

## [0.21.39](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.38...runner-supervisor-v0.21.39) (2026-11-05)

## [0.21.38](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.37...runner-supervisor-v0.21.38) (2026-11-05)


### Refactoring

* **test-support:** centralize asynchronous tracing capture policies ([#45412](https://github.com/okou-ai/okou/issues/45412)) ([754c972](https://github.com/okou-ai/okou/commit/754c9729deefd62bfa5efdb7eba12a551773526a))

## [0.21.37](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.36...runner-supervisor-v0.21.37) (2026-11-05)

## [0.21.36](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.35...runner-supervisor-v0.21.36) (2026-11-05)

## [0.21.35](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.34...runner-supervisor-v0.21.35) (2026-11-05)

## [0.21.34](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.33...runner-supervisor-v0.21.34) (2026-11-05)

## [0.21.33](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.32...runner-supervisor-v0.21.33) (2026-11-04)

## [0.21.32](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.31...runner-supervisor-v0.21.32) (2026-11-04)


### Refactoring

* **runner:** retire withdrawn optional blank preparation ([#45190](https://github.com/okou-ai/okou/issues/45190)) ([e5dd518](https://github.com/okou-ai/okou/commit/e5dd51855865ccd8af3ef50a3ee32b4064c2d208))

## [0.21.31](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.30...runner-supervisor-v0.21.31) (2026-11-04)

## [0.21.30](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.29...runner-supervisor-v0.21.30) (2026-11-04)

## [0.21.29](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.28...runner-supervisor-v0.21.29) (2026-11-04)


### Refactoring

* **runner-supervisor:** centralize claimed setup panic settlement ([#45025](https://github.com/okou-ai/okou/issues/45025)) ([cd8d7a3](https://github.com/okou-ai/okou/commit/cd8d7a3f1ebe8ea3fbb63f3c07b53f557f5408ce))

## [0.21.28](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.27...runner-supervisor-v0.21.28) (2026-11-03)

## [0.21.27](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.26...runner-supervisor-v0.21.27) (2026-11-03)

## [0.21.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.25...runner-supervisor-v0.21.26) (2026-11-03)

## [0.21.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.24...runner-supervisor-v0.21.25) (2026-11-03)

## [0.21.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.23...runner-supervisor-v0.21.24) (2026-11-03)

## [0.21.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.22...runner-supervisor-v0.21.23) (2026-11-03)

## [0.21.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.21...runner-supervisor-v0.21.22) (2026-11-03)


### Refactoring

* **runner:** reuse applied instructions and normalize claim storage ([#44702](https://github.com/okou-ai/okou/issues/44702)) ([0265020](https://github.com/okou-ai/okou/commit/0265020ba6235f07e0a03027826c336cceeee4eb))

## [0.21.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.20...runner-supervisor-v0.21.21) (2026-11-02)


### Bug Fixes

* **runner:** preserve guest preparation on user cancellation ([#44719](https://github.com/okou-ai/okou/issues/44719)) ([d59586e](https://github.com/okou-ai/okou/commit/d59586ea87dde47e3f100f47d51666db4f0c2f96))

## [0.21.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.19...runner-supervisor-v0.21.20) (2026-11-02)

## [0.21.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.18...runner-supervisor-v0.21.19) (2026-11-02)

## [0.21.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.17...runner-supervisor-v0.21.18) (2026-11-02)


### Refactoring

* **runner:** unify content bundle caching through storage planning ([#44595](https://github.com/okou-ai/okou/issues/44595)) ([71bb2b9](https://github.com/okou-ai/okou/commit/71bb2b9ff1b61f769497d6af79af182dbf510209))

## [0.21.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.16...runner-supervisor-v0.21.17) (2026-11-02)

## [0.21.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.15...runner-supervisor-v0.21.16) (2026-11-02)

## [0.21.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.14...runner-supervisor-v0.21.15) (2026-11-01)


### Refactoring

* **rust:** consolidate remaining test modules ([#44510](https://github.com/okou-ai/okou/issues/44510)) ([118202f](https://github.com/okou-ai/okou/commit/118202f39eea0d0872205d09a1ef19f90882fad9))


### Performance Improvements

* **runner:** warm firewall catalogs before admitting work ([#44528](https://github.com/okou-ai/okou/issues/44528)) ([1814a6d](https://github.com/okou-ai/okou/commit/1814a6d49bc2d0e20788e71144f30409fff9a0cc))

## [0.21.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.13...runner-supervisor-v0.21.14) (2026-11-01)

## [0.21.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.12...runner-supervisor-v0.21.13) (2026-11-01)

## [0.21.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.11...runner-supervisor-v0.21.12) (2026-10-31)

## [0.21.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.10...runner-supervisor-v0.21.11) (2026-10-31)

## [0.21.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.9...runner-supervisor-v0.21.10) (2026-10-31)

## [0.21.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.8...runner-supervisor-v0.21.9) (2026-10-31)


### Refactoring

* **runner:** retire legacy content delivery ([#44383](https://github.com/okou-ai/okou/issues/44383)) ([aa52387](https://github.com/okou-ai/okou/commit/aa52387e9a4e19abdae3d5ab7a7be54f6b10fafd))

## [0.21.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.7...runner-supervisor-v0.21.8) (2026-10-31)

## [0.21.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.6...runner-supervisor-v0.21.7) (2026-10-30)

## [0.21.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.5...runner-supervisor-v0.21.6) (2026-10-30)

## [0.21.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.4...runner-supervisor-v0.21.5) (2026-10-30)

## [0.21.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.3...runner-supervisor-v0.21.4) (2026-10-30)

## [0.21.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.2...runner-supervisor-v0.21.3) (2026-10-30)

## [0.21.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.1...runner-supervisor-v0.21.2) (2026-10-30)

## [0.21.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.21.0...runner-supervisor-v0.21.1) (2026-10-30)

## [0.21.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.53...runner-supervisor-v0.21.0) (2026-10-30)


### Features

* prepare content-addressed instruction and workflow bundles ([#44189](https://github.com/okou-ai/okou/issues/44189)) ([fc8f994](https://github.com/okou-ai/okou/commit/fc8f99468cc7946843620ff655ae22c09f9cb2ae))

## [0.20.53](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.52...runner-supervisor-v0.20.53) (2026-10-30)


### Bug Fixes

* log claude account verification failures at info ([#44165](https://github.com/okou-ai/okou/issues/44165)) ([6c13dec](https://github.com/okou-ai/okou/commit/6c13dec6a6f7d0ed8981656fc309c0a4e44a254d))

## [0.20.52](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.51...runner-supervisor-v0.20.52) (2026-10-29)

## [0.20.51](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.50...runner-supervisor-v0.20.51) (2026-10-29)

## [0.20.50](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.49...runner-supervisor-v0.20.50) (2026-10-29)

## [0.20.49](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.48...runner-supervisor-v0.20.49) (2026-10-29)

## [0.20.48](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.47...runner-supervisor-v0.20.48) (2026-10-29)


### Bug Fixes

* **runner:** unify predecessor home discovery and bounded routing ([#43655](https://github.com/okou-ai/okou/issues/43655)) ([2c512a7](https://github.com/okou-ai/okou/commit/2c512a7542a0adbf22d72e278dc8acdd52a10a6c))


### Performance Improvements

* prepare metadata-only workflow claims and downloads ([#43667](https://github.com/okou-ai/okou/issues/43667)) ([6fd2905](https://github.com/okou-ai/okou/commit/6fd29050029b5a521f75d0500e9876a11649afe6)) [#43642](https://github.com/okou-ai/okou/issues/43642)

## [0.20.47](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.46...runner-supervisor-v0.20.47) (2026-10-28)


### Bug Fixes

* **pi:** classify opaque codex bad requests ([#43630](https://github.com/okou-ai/okou/issues/43630)) ([fd956ef](https://github.com/okou-ai/okou/commit/fd956ef072e4118fdc15a39febed4e286f479b5d))

## [0.20.46](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.45...runner-supervisor-v0.20.46) (2026-10-28)

## [0.20.45](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.44...runner-supervisor-v0.20.45) (2026-10-27)

## [0.20.44](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.43...runner-supervisor-v0.20.44) (2026-10-27)

## [0.20.43](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.42...runner-supervisor-v0.20.43) (2026-10-27)

## [0.20.42](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.41...runner-supervisor-v0.20.42) (2026-10-27)


### Performance Improvements

* **runner:** reclaim idle sandboxes from available memory ([#43374](https://github.com/okou-ai/okou/issues/43374)) ([bab7580](https://github.com/okou-ai/okou/commit/bab758057ab28609d93a83ab2b1cfd79b054c4e4))

## [0.20.41](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.40...runner-supervisor-v0.20.41) (2026-10-27)

## [0.20.40](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.39...runner-supervisor-v0.20.40) (2026-10-27)


### Bug Fixes

* classify all-endpoint model guardrail refusals ([#43337](https://github.com/okou-ai/okou/issues/43337)) ([c2a90f0](https://github.com/okou-ai/okou/commit/c2a90f0c2bf594775579b7b00c27e3cad6d87a19))

## [0.20.39](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.38...runner-supervisor-v0.20.39) (2026-10-27)


### Bug Fixes

* **runner-supervisor:** retain heartbeat drain send custody ([#43253](https://github.com/okou-ai/okou/issues/43253)) ([c58fa1c](https://github.com/okou-ai/okou/commit/c58fa1ce4be75d0406cae28a8d3ec898720bee1b))
* **runner:** remove snapshot memory prefetch ([#43220](https://github.com/okou-ai/okou/issues/43220)) ([9da4c0b](https://github.com/okou-ai/okou/commit/9da4c0b2ef35464a1be4bdb1ea9cb897da14cf3d))


### Refactoring

* **runner-supervisor:** reuse signal task custody guard ([#43266](https://github.com/okou-ai/okou/issues/43266)) ([7460f2e](https://github.com/okou-ai/okou/commit/7460f2e6aa39a9b864915a0f1f9a331458305caa))

## [0.20.38](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.37...runner-supervisor-v0.20.38) (2026-10-26)

## [0.20.37](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.36...runner-supervisor-v0.20.37) (2026-10-26)

## [0.20.36](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.35...runner-supervisor-v0.20.36) (2026-10-26)

## [0.20.35](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.34...runner-supervisor-v0.20.35) (2026-10-26)

## [0.20.34](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.33...runner-supervisor-v0.20.34) (2026-10-26)

## [0.20.33](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.32...runner-supervisor-v0.20.33) (2026-10-26)


### Refactoring

* **guest-contracts:** retire obsolete event-upload failure class ([#43010](https://github.com/okou-ai/okou/issues/43010)) ([9baa346](https://github.com/okou-ai/okou/commit/9baa346113c4e0b241ae71579b3019f5361c9364))

## [0.20.32](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.31...runner-supervisor-v0.20.32) (2026-10-26)

## [0.20.31](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.30...runner-supervisor-v0.20.31) (2026-10-26)

## [0.20.30](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.29...runner-supervisor-v0.20.30) (2026-10-25)

## [0.20.29](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.28...runner-supervisor-v0.20.29) (2026-10-25)

## [0.20.28](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.27...runner-supervisor-v0.20.28) (2026-10-25)

## [0.20.27](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.26...runner-supervisor-v0.20.27) (2026-10-25)

## [0.20.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.25...runner-supervisor-v0.20.26) (2026-10-25)

## [0.20.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.24...runner-supervisor-v0.20.25) (2026-10-24)


### Refactoring

* **runner:** remove decoded-v1 compatibility and migration ([#42753](https://github.com/okou-ai/okou/issues/42753)) ([cb66502](https://github.com/okou-ai/okou/commit/cb665021a8cd1b98cd493a9b34178145cfbc3456))

## [0.20.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.23...runner-supervisor-v0.20.24) (2026-10-24)


### Performance Improvements

* **runner:** pack and migrate decoded cache payloads ([#42706](https://github.com/okou-ai/okou/issues/42706)) ([794505c](https://github.com/okou-ai/okou/commit/794505c65589d18c4900e40e90fd9d678e54c0d5))

## [0.20.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.22...runner-supervisor-v0.20.23) (2026-10-23)

## [0.20.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.21...runner-supervisor-v0.20.22) (2026-10-23)

## [0.20.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.20...runner-supervisor-v0.20.21) (2026-10-23)


### Refactoring

* **workflows:** prepare attachments outside storage ([#42563](https://github.com/okou-ai/okou/issues/42563)) ([c2d0e48](https://github.com/okou-ai/okou/commit/c2d0e488e938512e55dce8ab199046a7f16d7b1c))

## [0.20.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.19...runner-supervisor-v0.20.20) (2026-10-23)


### Refactoring

* remove remaining retired pi memory contracts ([#42544](https://github.com/okou-ai/okou/issues/42544)) ([f61b214](https://github.com/okou-ai/okou/commit/f61b21485c8c369277aaa5ea89296879d838e1c6))

## [0.20.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.18...runner-supervisor-v0.20.19) (2026-10-23)

## [0.20.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.17...runner-supervisor-v0.20.18) (2026-10-23)

## [0.20.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.16...runner-supervisor-v0.20.17) (2026-10-23)


### Bug Fixes

* **runner:** join accepted fresh archive work during teardown ([#42501](https://github.com/okou-ai/okou/issues/42501)) ([41fea75](https://github.com/okou-ai/okou/commit/41fea75afe9f758e58738a82065b3f9fedf39db2))

## [0.20.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.15...runner-supervisor-v0.20.16) (2026-10-23)

## [0.20.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.14...runner-supervisor-v0.20.15) (2026-10-23)


### Bug Fixes

* **runner:** start snapshot warming under supervised ownership ([#42430](https://github.com/okou-ai/okou/issues/42430)) ([9eeb785](https://github.com/okou-ai/okou/commit/9eeb785fc508e7948a905b645e39c8a1cb3a4ddc))

## [0.20.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.13...runner-supervisor-v0.20.14) (2026-10-23)

## [0.20.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.12...runner-supervisor-v0.20.13) (2026-10-22)


### Refactoring

* **runner:** retire unused guarded retirement adapter ([#42383](https://github.com/okou-ai/okou/issues/42383)) ([78bc0bb](https://github.com/okou-ai/okou/commit/78bc0bb062d73453d616946ca3f979a82c934d52))

## [0.20.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.11...runner-supervisor-v0.20.12) (2026-10-22)

## [0.20.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.10...runner-supervisor-v0.20.11) (2026-10-22)


### Bug Fixes

* **runner-lifecycle:** clarify unconfirmed status publication ([#42282](https://github.com/okou-ai/okou/issues/42282)) ([ab41e91](https://github.com/okou-ai/okou/commit/ab41e915050921f65f97edbf7c26c3ee50a30ea0))
* **runner:** recover disk-full startup through blank and cold ([#42289](https://github.com/okou-ai/okou/issues/42289)) ([b7a350a](https://github.com/okou-ai/okou/commit/b7a350adb56582cb54d7dfcbc22ec34a224bd162))

## [0.20.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.9...runner-supervisor-v0.20.10) (2026-10-22)

## [0.20.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.8...runner-supervisor-v0.20.9) (2026-10-22)

## [0.20.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.7...runner-supervisor-v0.20.8) (2026-10-22)


### Bug Fixes

* **runner:** retain codex unsupported-model reason ([#42205](https://github.com/okou-ai/okou/issues/42205)) ([31e9926](https://github.com/okou-ai/okou/commit/31e9926e700a6e96a2f6f50839f8ab9fe3fd4fff))

## [0.20.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.6...runner-supervisor-v0.20.7) (2026-10-22)

## [0.20.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.5...runner-supervisor-v0.20.6) (2026-10-22)

## [0.20.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.4...runner-supervisor-v0.20.5) (2026-10-21)


### Refactoring

* **runner:** retire scheduling history generation identity ([#41998](https://github.com/okou-ai/okou/issues/41998)) ([39dbd2a](https://github.com/okou-ai/okou/commit/39dbd2a10242e3e1d9241d8b81c034258f10f842))

## [0.20.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.3...runner-supervisor-v0.20.4) (2026-10-21)


### Bug Fixes

* **runner:** hand off reusable non-success predecessors with home custody ([#42000](https://github.com/okou-ai/okou/issues/42000)) ([cd921b9](https://github.com/okou-ai/okou/commit/cd921b9542b8d9ffc50fe934a2a1cc6e156ba530))

## [0.20.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.2...runner-supervisor-v0.20.3) (2026-10-21)


### Bug Fixes

* **runner:** report event delivery response observations ([#41984](https://github.com/okou-ai/okou/issues/41984)) ([475bb68](https://github.com/okou-ai/okou/commit/475bb6814312a44d248c696149dfae0364418dd7))

## [0.20.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.1...runner-supervisor-v0.20.2) (2026-10-21)

## [0.20.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.20.0...runner-supervisor-v0.20.1) (2026-10-21)

## [0.20.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.19.3...runner-supervisor-v0.20.0) (2026-10-20)


### Features

* **runner:** track resource producers and prepare source matching ([#41900](https://github.com/okou-ai/okou/issues/41900)) ([f762cad](https://github.com/okou-ai/okou/commit/f762cada760922b815c9ad6d32012be39c5a3c08))

## [0.19.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.19.2...runner-supervisor-v0.19.3) (2026-10-20)


### Refactoring

* retire agent instruction storage ([#41860](https://github.com/okou-ai/okou/issues/41860)) ([b4a90a6](https://github.com/okou-ai/okou/commit/b4a90a6b3f79527f91836df6a2bcc8fe81c622e8))

## [0.19.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.19.1...runner-supervisor-v0.19.2) (2026-10-20)


### Refactoring

* retire sandbox file debugging stack ([#41808](https://github.com/okou-ai/okou/issues/41808)) ([430cb92](https://github.com/okou-ai/okou/commit/430cb92b5431e1554d0a1dceed6d9cfb27762921))
* **runner:** require explicit finalizing resource sources ([#41825](https://github.com/okou-ai/okou/issues/41825)) ([52e13a4](https://github.com/okou-ai/okou/commit/52e13a4346eb63d84ef247820acd8f09c709619c))

## [0.19.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.19.0...runner-supervisor-v0.19.1) (2026-10-20)


### Bug Fixes

* **api:** prefer same-host runners for draining predecessor homes ([#41799](https://github.com/okou-ai/okou/issues/41799)) ([ca63626](https://github.com/okou-ai/okou/commit/ca6362664686066960a89b36b4c99c2beee508d0))

## [0.19.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.18.1...runner-supervisor-v0.19.0) (2026-10-20)


### Features

* **runner:** prepare owned peer home waits and hostname heartbeats ([#41747](https://github.com/okou-ai/okou/issues/41747)) ([61c7678](https://github.com/okou-ai/okou/commit/61c7678ee8630a0e3f15ec314eadbf4058bb4e54))

## [0.18.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.18.0...runner-supervisor-v0.18.1) (2026-10-20)

## [0.18.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.16...runner-supervisor-v0.18.0) (2026-10-20)


### Features

* **runner:** prepare independent finalizing source admission ([#41683](https://github.com/okou-ai/okou/issues/41683)) ([b610ff6](https://github.com/okou-ai/okou/commit/b610ff61043274157618e3925b13a66dc56ef84b))


### Bug Fixes

* log provider image-size rejections as expected input failures ([#41635](https://github.com/okou-ai/okou/issues/41635)) ([d0bce92](https://github.com/okou-ai/okou/commit/d0bce92f6c403596f5f2210fe24051f452d53ecb))
* **runner:** report initial cache inventory before running ([#41556](https://github.com/okou-ai/okou/issues/41556)) ([2b4d023](https://github.com/okou-ai/okou/commit/2b4d023eb3b6d97269d2bbe71a5d8395ae5c2763))
* **runner:** retain native codex failure evidence ([#41632](https://github.com/okou-ai/okou/issues/41632)) ([4688a72](https://github.com/okou-ai/okou/commit/4688a72a87552541b43c80769a926907f5e74921))

## [0.17.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.15...runner-supervisor-v0.17.16) (2026-10-19)


### Bug Fixes

* **runner:** reuse finalizing cancelled and failed predecessors ([#41492](https://github.com/okou-ai/okou/issues/41492)) ([204439c](https://github.com/okou-ai/okou/commit/204439c4147e9e1f68860ac0ba1000d6d7b4dd3b))


### Refactoring

* **rust:** retire the home-cache capacity compatibility flock ([#41437](https://github.com/okou-ai/okou/issues/41437)) ([d23a9b4](https://github.com/okou-ai/okou/commit/d23a9b4f9a8cea2ce4f0250e3ec068a1d829cbcd))

## [0.17.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.14...runner-supervisor-v0.17.15) (2026-10-19)

## [0.17.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.13...runner-supervisor-v0.17.14) (2026-10-19)

## [0.17.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.12...runner-supervisor-v0.17.13) (2026-10-19)

## [0.17.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.11...runner-supervisor-v0.17.12) (2026-10-19)

## [0.17.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.10...runner-supervisor-v0.17.11) (2026-10-19)

## [0.17.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.9...runner-supervisor-v0.17.10) (2026-10-19)

## [0.17.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.8...runner-supervisor-v0.17.9) (2026-10-19)


### Performance Improvements

* **runner:** claim before the late reuse recheck ([#40977](https://github.com/okou-ai/okou/issues/40977)) ([0222df9](https://github.com/okou-ai/okou/commit/0222df983231b88b389ac64a9f779b123f7496a8))
* **runner:** keep blank inventory publication off the reactor ([#41014](https://github.com/okou-ai/okou/issues/41014)) ([ab78a3e](https://github.com/okou-ai/okou/commit/ab78a3e9b08e96312963672353711c8341a11d88))
* **runner:** keep claimed activation off the reactor ([#41022](https://github.com/okou-ai/okou/issues/41022)) ([12b7427](https://github.com/okou-ai/okou/commit/12b742772962039adacb7d690e5bcb7cd843d65d))

## [0.17.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.7...runner-supervisor-v0.17.8) (2026-10-17)


### Bug Fixes

* **runner:** admit claims using reclaimable parked capacity ([#40942](https://github.com/okou-ai/okou/issues/40942)) ([4be79e5](https://github.com/okou-ai/okou/commit/4be79e5a74bdc54d26efe2ebb301f86054076f11))

## [0.17.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.6...runner-supervisor-v0.17.7) (2026-10-17)

## [0.17.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.5...runner-supervisor-v0.17.6) (2026-10-17)

## [0.17.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.4...runner-supervisor-v0.17.5) (2026-10-17)

## [0.17.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.3...runner-supervisor-v0.17.4) (2026-10-17)

## [0.17.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.2...runner-supervisor-v0.17.3) (2026-10-16)

## [0.17.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.1...runner-supervisor-v0.17.2) (2026-10-16)

## [0.17.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.17.0...runner-supervisor-v0.17.1) (2026-10-16)


### Bug Fixes

* **runner:** stop background home cache gc during drain ([#40721](https://github.com/okou-ai/okou/issues/40721)) ([f32f299](https://github.com/okou-ai/okou/commit/f32f2993681e4b7074b7789ce3cc5f4e0ac373dd))

## [0.17.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.13...runner-supervisor-v0.17.0) (2026-10-16)


### Features

* **runner:** retain home cache by filesystem pressure ([#40658](https://github.com/okou-ai/okou/issues/40658)) ([713e66c](https://github.com/okou-ai/okou/commit/713e66cc7d558d4626834ea5186cfa0f2517e207))

## [0.16.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.12...runner-supervisor-v0.16.13) (2026-10-16)

## [0.16.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.11...runner-supervisor-v0.16.12) (2026-10-16)


### Performance Improvements

* **runner:** reconcile home inventory by cache key ([#40537](https://github.com/okou-ai/okou/issues/40537)) ([48f5e09](https://github.com/okou-ai/okou/commit/48f5e09b52fcd10baaabf949d797c67837f651d3))

## [0.16.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.10...runner-supervisor-v0.16.11) (2026-10-16)


### Refactoring

* **runner-supervisor:** own speculative claim observation ([#40566](https://github.com/okou-ai/okou/issues/40566)) ([17fb160](https://github.com/okou-ai/okou/commit/17fb160970a50133dc45963151d4369d05ff56b3))

## [0.16.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.9...runner-supervisor-v0.16.10) (2026-10-16)


### Refactoring

* retire session history archive protocol ([#40528](https://github.com/okou-ai/okou/issues/40528)) ([1e9a4cf](https://github.com/okou-ai/okou/commit/1e9a4cf4fa6fb43dad8fad1caedc480df0ef7a41))

## [0.16.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.8...runner-supervisor-v0.16.9) (2026-10-16)


### Bug Fixes

* **runner:** preserve unused home cache until seed handoff ([#40467](https://github.com/okou-ai/okou/issues/40467)) ([3af329d](https://github.com/okou-ai/okou/commit/3af329d2001560a53ec2525e6c4cc9e9c375c6ae))

## [0.16.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.7...runner-supervisor-v0.16.8) (2026-10-15)

## [0.16.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.6...runner-supervisor-v0.16.7) (2026-10-15)


### Refactoring

* **runner-supervisor:** represent claimed activation ownership safely ([#40405](https://github.com/okou-ai/okou/issues/40405)) ([de20d41](https://github.com/okou-ai/okou/commit/de20d41e607323a1973e6234f22b8dd0d8bd60d2))

## [0.16.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.5...runner-supervisor-v0.16.6) (2026-10-15)


### Performance Improvements

* **test:** acknowledge supervisor startup reports in reactor fixtures ([#40340](https://github.com/okou-ai/okou/issues/40340)) ([edcf551](https://github.com/okou-ai/okou/commit/edcf55171391d7f32c22d21b6d5cd6f00eb47bd4))

## [0.16.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.4...runner-supervisor-v0.16.5) (2026-10-15)


### Refactoring

* **runner-supervisor:** share proxy recovery event handling ([#40309](https://github.com/okou-ai/okou/issues/40309)) ([3cd182f](https://github.com/okou-ai/okou/commit/3cd182f6317f08f34c2aaa481670bf4597e8d7e8))

## [0.16.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.3...runner-supervisor-v0.16.4) (2026-10-15)

## [0.16.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.2...runner-supervisor-v0.16.3) (2026-10-15)


### Refactoring

* **runner:** consolidate home reuse observations ([#40207](https://github.com/okou-ai/okou/issues/40207)) ([2511826](https://github.com/okou-ai/okou/commit/25118260fc61ef6317a98dda0194b0fb9a11f5fa))

## [0.16.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.1...runner-supervisor-v0.16.2) (2026-10-15)

## [0.16.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.16.0...runner-supervisor-v0.16.1) (2026-10-15)


### Refactoring

* **runner-supervisor:** retain terminal heartbeat context ([#40199](https://github.com/okou-ai/okou/issues/40199)) ([14777d5](https://github.com/okou-ai/okou/commit/14777d5e9afee691183ca81cc6ea3dadee11e811))

## [0.16.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.15.0...runner-supervisor-v0.16.0) (2026-10-15)


### Features

* **runner:** record cache routing and inventory outcomes ([#40171](https://github.com/okou-ai/okou/issues/40171)) ([8d94f8f](https://github.com/okou-ai/okou/commit/8d94f8f0b601173b3fe6cb5431f48cb916959226))

## [0.15.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.14.0...runner-supervisor-v0.15.0) (2026-10-15)


### Features

* **runner:** record first-run context and actual home reuse ([#39955](https://github.com/okou-ai/okou/issues/39955)) ([f0577eb](https://github.com/okou-ai/okou/commit/f0577ebc54bdb82e28c225184a7a084080054afd))
* **runner:** record home outcomes through sandbox operations ([#40086](https://github.com/okou-ai/okou/issues/40086)) ([4118750](https://github.com/okou-ai/okou/commit/4118750fb48f30654288719da44c30ae8dc08a68))


### Refactoring

* retire legacy run reuse outcome metadata ([#40102](https://github.com/okou-ai/okou/issues/40102)) ([005af49](https://github.com/okou-ai/okou/commit/005af4965ced3ca60293140d6ede62ec5acaeaeb))
* **runner-supervisor:** own maintenance task lifecycle ([#40101](https://github.com/okou-ai/okou/issues/40101)) ([b6f69ac](https://github.com/okou-ai/okou/commit/b6f69acea79623aa9d2997d9d026587356d84eb9))
* **runner-supervisor:** own pending candidate wakeup state ([#40106](https://github.com/okou-ai/okou/issues/40106)) ([16f06c4](https://github.com/okou-ai/okou/commit/16f06c452d34ffb1a5aa96eb892193893d001013))
* **runner-supervisor:** own soft-drain state ([#40066](https://github.com/okou-ai/okou/issues/40066)) ([e9a2f5e](https://github.com/okou-ai/okou/commit/e9a2f5eca38fc936ed56da70ed57d8eff0d495f7))
* **runner-supervisor:** pair ordinary blank preparation ownership ([#40118](https://github.com/okou-ai/okou/issues/40118)) ([bb0a133](https://github.com/okou-ai/okou/commit/bb0a13306e1cd1794abac9f304acce13bb964fd9))
* **runner-supervisor:** share committed idle publication ([#40062](https://github.com/okou-ai/okou/issues/40062)) ([7da4f1f](https://github.com/okou-ai/okou/commit/7da4f1f2e98f3ca56c015581e11d7209564f847c))

## [0.14.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.9...runner-supervisor-v0.14.0) (2026-10-14)


### Features

* persist sandbox startup path on agent runs ([#39972](https://github.com/okou-ai/okou/issues/39972)) ([db59569](https://github.com/okou-ai/okou/commit/db595699439f7f221fb5df8b9eba14a9a4faac73))

## [0.13.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.8...runner-supervisor-v0.13.9) (2026-10-14)


### Refactoring

* **runner-supervisor:** own startup resources and rollback ([#40028](https://github.com/okou-ai/okou/issues/40028)) ([68dabea](https://github.com/okou-ai/okou/commit/68dabea4f59c75adf45f1e67890c7b0f5bb7d34d))

## [0.13.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.7...runner-supervisor-v0.13.8) (2026-10-14)

## [0.13.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.6...runner-supervisor-v0.13.7) (2026-10-14)

## [0.13.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.5...runner-supervisor-v0.13.6) (2026-10-14)

## [0.13.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.4...runner-supervisor-v0.13.5) (2026-10-14)

## [0.13.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.3...runner-supervisor-v0.13.4) (2026-10-14)


### Refactoring

* **runner-supervisor:** share terminal finalization completion ([#39930](https://github.com/okou-ai/okou/issues/39930)) ([d34c7bf](https://github.com/okou-ai/okou/commit/d34c7bf1279cd3175e8f089ca0118d5314e7fdcb))

## [0.13.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.2...runner-supervisor-v0.13.3) (2026-10-14)

## [0.13.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.1...runner-supervisor-v0.13.2) (2026-10-14)

## [0.13.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.13.0...runner-supervisor-v0.13.1) (2026-10-14)

## [0.13.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.12.5...runner-supervisor-v0.13.0) (2026-10-13)


### Features

* **runner:** guard pressure-aware blank preparation ([#39714](https://github.com/okou-ai/okou/issues/39714)) ([222a737](https://github.com/okou-ai/okou/commit/222a7379600a80b09cdd55de123be6ebc81745e4))

## [0.12.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.12.4...runner-supervisor-v0.12.5) (2026-10-13)

## [0.12.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.12.3...runner-supervisor-v0.12.4) (2026-10-13)

## [0.12.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.12.2...runner-supervisor-v0.12.3) (2026-10-13)

## [0.12.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.12.1...runner-supervisor-v0.12.2) (2026-10-13)


### Refactoring

* **runner-supervisor:** converge early startup failure cleanup ([#39687](https://github.com/okou-ai/okou/issues/39687)) ([0bb4f3d](https://github.com/okou-ai/okou/commit/0bb4f3d023e59462f30f7e491d03dcb42f5c8ba2))


### Performance Improvements

* **runner:** keep home cache checkout responsive under disk pressure ([#39686](https://github.com/okou-ai/okou/issues/39686)) ([fd23875](https://github.com/okou-ai/okou/commit/fd23875657a8480aa01b7bd6af22da60d5d7a26d))

## [0.12.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.12.0...runner-supervisor-v0.12.1) (2026-10-13)


### Refactoring

* clarify history and memory publication terminology ([#39590](https://github.com/okou-ai/okou/issues/39590)) ([f823402](https://github.com/okou-ai/okou/commit/f8234029d7e29d76cc64ea09d8210c34e1c07f28))

## [0.12.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.11.1...runner-supervisor-v0.12.0) (2026-10-13)


### Features

* **runner:** own pressure-gated snapshot prefetch ([#39624](https://github.com/okou-ai/okou/issues/39624)) ([d4eb35a](https://github.com/okou-ai/okou/commit/d4eb35a53cf3859cc2702cded172449c1fbc3f2c))

## [0.11.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.11.0...runner-supervisor-v0.11.1) (2026-10-13)


### Bug Fixes

* **runner:** retain required pool saving custody ([#39468](https://github.com/okou-ai/okou/issues/39468)) ([596aa18](https://github.com/okou-ai/okou/commit/596aa189a2baf22192a1574dc07d001bcf5c7853))

## [0.11.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.10.4...runner-supervisor-v0.11.0) (2026-10-12)


### Features

* **runner:** execute independent guarded idle pressure waves ([#39407](https://github.com/okou-ai/okou/issues/39407)) ([5db6f8c](https://github.com/okou-ai/okou/commit/5db6f8cd8ed61ac7e2552bac808806c67ecea4e9))


### Performance Improvements

* **runner:** address home caches independently of rootfs ([#39421](https://github.com/okou-ai/okou/issues/39421)) ([01c57b8](https://github.com/okou-ai/okou/commit/01c57b82a8fd464599460502ae2fd012909792e9))

## [0.10.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.10.3...runner-supervisor-v0.10.4) (2026-10-12)

## [0.10.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.10.2...runner-supervisor-v0.10.3) (2026-10-12)

## [0.10.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.10.1...runner-supervisor-v0.10.2) (2026-10-12)

## [0.10.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.10.0...runner-supervisor-v0.10.1) (2026-10-12)

## [0.10.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.9.1...runner-supervisor-v0.10.0) (2026-10-12)


### Features

* **runner:** retain guarded speculative activation rollback owners ([#39102](https://github.com/okou-ai/okou/issues/39102)) ([98bc4ab](https://github.com/okou-ai/okou/commit/98bc4abcf887e228c96bfa519de0af71286fc3b0))

## [0.9.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.9.0...runner-supervisor-v0.9.1) (2026-10-12)

## [0.9.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.8.0...runner-supervisor-v0.9.0) (2026-10-12)


### Features

* **runner:** retain guarded ordinary activation cleanup owners ([#39073](https://github.com/okou-ai/okou/issues/39073)) ([9d380c4](https://github.com/okou-ai/okou/commit/9d380c4e66d449bc99663447dac4aca71e1e5547))


### Refactoring

* **runner:** retire workspace protocol and application sql ([#38837](https://github.com/okou-ai/okou/issues/38837)) ([a932f1f](https://github.com/okou-ai/okou/commit/a932f1f86ae10eb624fa3ff3bccc851ba4809a7e))

## [0.8.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.7.0...runner-supervisor-v0.8.0) (2026-10-11)


### Features

* **runner:** guard pool replacement and aged conversion ([#39020](https://github.com/okou-ai/okou/issues/39020)) ([cf992ee](https://github.com/okou-ai/okou/commit/cf992ee7d799e1aa6a2c40e0d79f2da15a218812))
* **runner:** persist wss sockets in shared home ([#38992](https://github.com/okou-ai/okou/issues/38992)) ([3ac8fdc](https://github.com/okou-ai/okou/commit/3ac8fdc9211315897c7c159f91d69bad107db2df))

## [0.7.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.6.2...runner-supervisor-v0.7.0) (2026-10-11)


### Features

* **runner:** add one-use ticket wss admission ([#37114](https://github.com/okou-ai/okou/issues/37114)) ([0eece1f](https://github.com/okou-ai/okou/commit/0eece1f399b9e1b357fa1b3c1b4a6d0699d21088))
* **runner:** admit fenced pool retirement before detach ([#38853](https://github.com/okou-ai/okou/issues/38853)) ([3a314cc](https://github.com/okou-ai/okou/commit/3a314cc4ebbf508aea4a9f2c4ae4f5be7d3d3618))
* **runner:** complete home cache disk visibility ([#38775](https://github.com/okou-ai/okou/issues/38775)) ([30c5539](https://github.com/okou-ai/okou/commit/30c5539999b0a90dfb693f0cc92c2cd29e6882d2))
* **runner:** guard captured idle retirement batches ([#38909](https://github.com/okou-ai/okou/issues/38909)) ([fd104c1](https://github.com/okou-ai/okou/commit/fd104c1aa7a59f32c234f007338be49f21e47036))
* **runner:** guard logical idle substitution ([#39001](https://github.com/okou-ai/okou/issues/39001)) ([31aee7e](https://github.com/okou-ai/okou/commit/31aee7e614d11f2fed54e5cb42078fedb5aa0670))
* **runner:** own guarded idle terminal phases ([#38823](https://github.com/okou-ai/okou/issues/38823)) ([909af6b](https://github.com/okou-ai/okou/commit/909af6b56aa1e45ac6d2ddef1ab7e2d4c7a99771))


### Bug Fixes

* **runner:** retain accepted idle cleanup through caller cancellation ([#38770](https://github.com/okou-ai/okou/issues/38770)) ([5feb5d6](https://github.com/okou-ai/okou/commit/5feb5d66c39f43d06d05c6f087c54bd6c4e8e658))

## [0.6.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.6.1...runner-supervisor-v0.6.2) (2026-10-10)


### Refactoring

* name native history and pi memory publications explicitly ([#38679](https://github.com/okou-ai/okou/issues/38679)) ([e5b1d4e](https://github.com/okou-ai/okou/commit/e5b1d4ed7bd2f8b54e01352e762e1f9eec5c3a39))
* simplify pi memory results and finalization diagnostics ([#38765](https://github.com/okou-ai/okou/issues/38765)) ([cdd6a0a](https://github.com/okou-ai/okou/commit/cdd6a0abe3f5880e98a02da8df5143232d7632e1))

## [0.6.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.6.0...runner-supervisor-v0.6.1) (2026-10-10)

## [0.6.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.5.2...runner-supervisor-v0.6.0) (2026-10-10)


### Features

* **runner:** retain home images with verified history ([#38498](https://github.com/okou-ai/okou/issues/38498)) ([8b100e4](https://github.com/okou-ai/okou/commit/8b100e433e5933242c418dbfe1c1f3efd15a9b87))


### Bug Fixes

* **runner:** bound active-input shutdown under guest backpressure ([#38591](https://github.com/okou-ai/okou/issues/38591)) ([648671b](https://github.com/okou-ai/okou/commit/648671bd07f959e25864029a81dbab13edef83c7))

## [0.5.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.5.1...runner-supervisor-v0.5.2) (2026-10-10)

## [0.5.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.5.0...runner-supervisor-v0.5.1) (2026-10-10)

## [0.5.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.4.1...runner-supervisor-v0.5.0) (2026-10-10)


### Features

* **runner:** add passive host memory observation and calibration ([#38370](https://github.com/okou-ai/okou/issues/38370)) ([851e18c](https://github.com/okou-ai/okou/commit/851e18cbe272e59863a06cb3193c3c4e92891c1a))


### Refactoring

* **pi:** retire unversioned model config execution ([#38449](https://github.com/okou-ai/okou/issues/38449)) ([c628473](https://github.com/okou-ai/okou/commit/c62847319cb3ebbd41259d662f47905a1cb39863))

## [0.4.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.4.0...runner-supervisor-v0.4.1) (2026-10-09)


### Documentation

* reorganize engineering guides and align testing policies ([#38421](https://github.com/okou-ai/okou/issues/38421)) ([60f5783](https://github.com/okou-ai/okou/commit/60f57836b2877b5e065bf27b7adf75c2f633b95d))

## [0.4.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.3.1...runner-supervisor-v0.4.0) (2026-10-09)


### Features

* **api:** prepare home cache affinity and runner state ([#38314](https://github.com/okou-ai/okou/issues/38314)) ([21ce097](https://github.com/okou-ai/okou/commit/21ce0978ad9a5bc7eddb94bc9d2bc25f1897095f))


### Bug Fixes

* **runner:** reconcile retained state and scrub terminal private files ([#38153](https://github.com/okou-ai/okou/issues/38153)) ([9824493](https://github.com/okou-ai/okou/commit/9824493f88b89ad219b243438d635e6cd085514b))


### CI

* use 20261008 toolchain images ([#37988](https://github.com/okou-ai/okou/issues/37988)) ([367fd6b](https://github.com/okou-ai/okou/commit/367fd6b83334f5b8f0f833e255854e1a3927c6bb))


### Refactoring

* assemble current run inputs without agent configuration ([#38004](https://github.com/okou-ai/okou/issues/38004)) ([22efd4b](https://github.com/okou-ai/okou/commit/22efd4b6b34872c0585a0d4c3778cb3b59d9d100))
* **runner:** move runtime reactor into runner-supervisor ([#38393](https://github.com/okou-ai/okou/issues/38393)) ([a5a1dd3](https://github.com/okou-ai/okou/commit/a5a1dd3ae25f19d65baed071cb15fa2a456cfb0a))

## [0.3.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.3.0...runner-supervisor-v0.3.1) (2026-10-09)

## [0.3.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.30...runner-supervisor-v0.3.0) (2026-10-09)


### Features

* **api:** prepare home cache affinity and runner state ([#38314](https://github.com/okou-ai/okou/issues/38314)) ([21ce097](https://github.com/okou-ai/okou/commit/21ce0978ad9a5bc7eddb94bc9d2bc25f1897095f))

## [0.2.30](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.29...runner-supervisor-v0.2.30) (2026-10-09)


### Bug Fixes

* **runner:** reconcile retained state and scrub terminal private files ([#38153](https://github.com/okou-ai/okou/issues/38153)) ([9824493](https://github.com/okou-ai/okou/commit/9824493f88b89ad219b243438d635e6cd085514b))

## [0.2.29](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.28...runner-supervisor-v0.2.29) (2026-10-09)

## [0.2.28](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.27...runner-supervisor-v0.2.28) (2026-10-08)

## [0.2.27](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.26...runner-supervisor-v0.2.27) (2026-10-08)

## [0.2.26](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.25...runner-supervisor-v0.2.26) (2026-10-08)


### Refactoring

* assemble current run inputs without agent configuration ([#38004](https://github.com/okou-ai/okou/issues/38004)) ([22efd4b](https://github.com/okou-ai/okou/commit/22efd4b6b34872c0585a0d4c3778cb3b59d9d100))

## [0.2.25](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.24...runner-supervisor-v0.2.25) (2026-10-08)

## [0.2.24](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.23...runner-supervisor-v0.2.24) (2026-10-07)

## [0.2.23](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.22...runner-supervisor-v0.2.23) (2026-10-07)

## [0.2.22](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.21...runner-supervisor-v0.2.22) (2026-10-07)

## [0.2.21](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.20...runner-supervisor-v0.2.21) (2026-10-04)

## [0.2.20](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.19...runner-supervisor-v0.2.20) (2026-10-03)

## [0.2.19](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.18...runner-supervisor-v0.2.19) (2026-10-03)

## [0.2.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.17...runner-supervisor-v0.2.18) (2026-10-02)

## [0.2.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.16...runner-supervisor-v0.2.17) (2026-10-02)

## [0.2.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.15...runner-supervisor-v0.2.16) (2026-10-01)

## [0.2.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.14...runner-supervisor-v0.2.15) (2026-10-01)

## [0.2.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.13...runner-supervisor-v0.2.14) (2026-10-01)

## [0.2.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.12...runner-supervisor-v0.2.13) (2026-10-01)

## [0.2.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.11...runner-supervisor-v0.2.12) (2026-10-01)

## [0.2.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.10...runner-supervisor-v0.2.11) (2026-10-01)

## [0.2.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.9...runner-supervisor-v0.2.10) (2026-09-30)

## [0.2.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.8...runner-supervisor-v0.2.9) (2026-09-30)

## [0.2.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.7...runner-supervisor-v0.2.8) (2026-09-30)

## [0.2.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.6...runner-supervisor-v0.2.7) (2026-09-30)

## [0.2.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.5...runner-supervisor-v0.2.6) (2026-09-30)

## [0.2.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.4...runner-supervisor-v0.2.5) (2026-09-30)

## [0.2.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.3...runner-supervisor-v0.2.4) (2026-09-29)

## [0.2.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.2...runner-supervisor-v0.2.3) (2026-09-29)

## [0.2.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.1...runner-supervisor-v0.2.2) (2026-09-29)

## [0.2.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.2.0...runner-supervisor-v0.2.1) (2026-09-28)

## [0.2.0](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.18...runner-supervisor-v0.2.0) (2026-09-28)


### Features

* **runner:** gate wss tickets on host ingress heartbeat ([#37192](https://github.com/okou-ai/okou/issues/37192)) ([00b5a33](https://github.com/okou-ai/okou/commit/00b5a334dceacc63b97978c57108d736822fd230))

## [0.1.18](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.17...runner-supervisor-v0.1.18) (2026-09-28)


### Refactoring

* **runner:** chat queue release 6 - steer endpoints and sandbox-first pi ([#37175](https://github.com/okou-ai/okou/issues/37175)) ([2ccafb0](https://github.com/okou-ai/okou/commit/2ccafb0e9add22ecefebd62785e7ecafe05a8ea7))

## [0.1.17](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.16...runner-supervisor-v0.1.17) (2026-09-28)

## [0.1.16](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.15...runner-supervisor-v0.1.16) (2026-09-27)

## [0.1.15](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.14...runner-supervisor-v0.1.15) (2026-09-26)

## [0.1.14](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.13...runner-supervisor-v0.1.14) (2026-09-26)


### Refactoring

* **runner:** move finalizing fallback lock policy to supervisor ([#36973](https://github.com/okou-ai/okou/issues/36973)) ([d7c10ee](https://github.com/okou-ai/okou/commit/d7c10eeaabd5380dd397b213a0481d3f5ed4dbe2))

## [0.1.13](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.12...runner-supervisor-v0.1.13) (2026-09-25)

## [0.1.12](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.11...runner-supervisor-v0.1.12) (2026-09-25)


### Bug Fixes

* retain runner affinity for active predecessor producers ([#36866](https://github.com/okou-ai/okou/issues/36866)) ([d90ba1e](https://github.com/okou-ai/okou/commit/d90ba1e7d4a7bc36c2c5f1abf168c1b1e83e657a))


### Refactoring

* **runner:** move exact idle pruning into supervisor ([#36882](https://github.com/okou-ai/okou/issues/36882)) ([12b4033](https://github.com/okou-ai/okou/commit/12b403370158b154381722841dd2de5dd531db5f))

## [0.1.11](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.10...runner-supervisor-v0.1.11) (2026-09-25)


### Refactoring

* **runner:** move pending candidate state to supervisor ([#36868](https://github.com/okou-ai/okou/issues/36868)) ([6efbff4](https://github.com/okou-ai/okou/commit/6efbff4941ee52d9fc2018806968ddaf3578b7ae))

## [0.1.10](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.9...runner-supervisor-v0.1.10) (2026-09-25)

## [0.1.9](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.8...runner-supervisor-v0.1.9) (2026-09-25)


### Refactoring

* **runner:** move post-executor completion coordination into supervisor ([#36820](https://github.com/okou-ai/okou/issues/36820)) ([e1cda49](https://github.com/okou-ai/okou/commit/e1cda4991d15e49f3b02af9d4c4980dff5e89be4))

## [0.1.8](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.7...runner-supervisor-v0.1.8) (2026-09-25)


### Refactoring

* **runner:** move pre-claim admission into supervisor ([#36759](https://github.com/okou-ai/okou/issues/36759)) ([7e6034c](https://github.com/okou-ai/okou/commit/7e6034cebc78a7ae296aaf0bd387ffac760c7f48))

## [0.1.7](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.6...runner-supervisor-v0.1.7) (2026-09-24)


### Refactoring

* **runner:** move claimed activation recovery into supervisor ([#36749](https://github.com/okou-ai/okou/issues/36749)) ([79d7840](https://github.com/okou-ai/okou/commit/79d7840392ad9bea2b092c1f5b7b1efb4cfd4016))
* **runner:** move claimed idle reservation into supervisor ([#36735](https://github.com/okou-ai/okou/issues/36735)) ([8e2e530](https://github.com/okou-ai/okou/commit/8e2e530700737a0439b36099d875c16c907ccbd1))
* **runner:** move finalizing arbitration into supervisor ([#36744](https://github.com/okou-ai/okou/issues/36744)) ([759a2a0](https://github.com/okou-ai/okou/commit/759a2a0e73c611059630b8eb147b53cafc6d1d18))

## [0.1.6](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.5...runner-supervisor-v0.1.6) (2026-09-24)


### Refactoring

* **runner:** move sandbox finalization into supervisor ([#36716](https://github.com/okou-ai/okou/issues/36716)) ([ad6aabe](https://github.com/okou-ai/okou/commit/ad6aabea7501cd2af5942027bf3387c262277cf1))

## [0.1.5](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.4...runner-supervisor-v0.1.5) (2026-09-24)


### Refactoring

* **runner:** move orphan ownership to supervisor ([#36668](https://github.com/okou-ai/okou/issues/36668)) ([f170598](https://github.com/okou-ai/okou/commit/f1705989c5e591f2c5ce1f7f26dafd245919b4c5))

## [0.1.4](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.3...runner-supervisor-v0.1.4) (2026-09-24)


### Refactoring

* **runner:** move heartbeat orchestration into supervisor ([#36588](https://github.com/okou-ai/okou/issues/36588)) ([ad07eb7](https://github.com/okou-ai/okou/commit/ad07eb72e7a1d5de3b3c308337f572262ce1b138))

## [0.1.3](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.2...runner-supervisor-v0.1.3) (2026-09-24)

## [0.1.2](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.1...runner-supervisor-v0.1.2) (2026-09-24)

## [0.1.1](https://github.com/okou-ai/okou/compare/runner-supervisor-v0.1.0...runner-supervisor-v0.1.1) (2026-09-24)


### Refactoring

* **runner:** extract idle orchestration supervisor ([#36548](https://github.com/okou-ai/okou/issues/36548)) ([52040cf](https://github.com/okou-ai/okou/commit/52040cf8ee4c98111707c2f2f742bbb295ec2951))
