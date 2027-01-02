# Changelog

## [1.61.5](https://github.com/okou-ai/okou/compare/okou-node-v1.61.4...okou-node-v1.61.5) (2027-01-02)


### Bug Fixes

* **node,api:** avoid dialer mkdir in sandboxes and clarify remote_setup usage ([#62323](https://github.com/okou-ai/okou/issues/62323)) ([7e5ded0](https://github.com/okou-ai/okou/commit/7e5ded0993a80844bbc9646a981fe67757dc6852))
* **node,app:** restart stale herdr-core and keep failed launches out of history ([#62324](https://github.com/okou-ai/okou/issues/62324)) ([6efe0a9](https://github.com/okou-ai/okou/commit/6efe0a9a331d5d1679c65baa47b7ef2159c13ee5))
* **okou-node:** enable iroh proxy_from_env for relay connections ([#62308](https://github.com/okou-ai/okou/issues/62308)) ([c71751b](https://github.com/okou-ai/okou/commit/c71751b7620dca4ab0585ca08a8c6c17f2cfbae9))


### Refactoring

* **cli,node:** expose native herdr-core CLI and remove agent restrictions ([#62316](https://github.com/okou-ai/okou/issues/62316)) ([3ca46e9](https://github.com/okou-ai/okou/commit/3ca46e9cf3b23ec80d51dc7af488d97993c9511c))
* **okou-node:** rename svc:fs tree transfer route and protocol to transfer ([#62286](https://github.com/okou-ai/okou/issues/62286)) ([f929438](https://github.com/okou-ai/okou/commit/f9294389fda9dbd3860f29867b4e6cd352418bf1))


### Performance Improvements

* **okou-node:** optimize svc:fs bulk overwrite overhead and macos apfs publish contention ([#62313](https://github.com/okou-ai/okou/issues/62313)) ([5a5624c](https://github.com/okou-ai/okou/commit/5a5624cdb18999dd99d96e97df198d2ad1819a49))

## [1.61.4](https://github.com/okou-ai/okou/compare/okou-node-v1.61.3...okou-node-v1.61.4) (2027-01-02)


### Performance Improvements

* **okou-node:** bypass node.js data plane and trim overwrite syscalls in svc:fs ([#62271](https://github.com/okou-ai/okou/issues/62271)) ([5afd797](https://github.com/okou-ai/okou/commit/5afd797d995b7870b3da1d75edc33fa7419d0854))

## [1.61.3](https://github.com/okou-ai/okou/compare/okou-node-v1.61.2...okou-node-v1.61.3) (2027-01-02)


### Refactoring

* **okou-node:** remove tree reuse negotiation and unify compare digest on blake3 ([#62152](https://github.com/okou-ai/okou/issues/62152)) ([4aeac8d](https://github.com/okou-ai/okou/commit/4aeac8d350a414ce1a4b2c09f69eaf68ab19978e))


### Performance Improvements

* **okou-node:** optimize packed reuse pipelining and publication locking ([#62173](https://github.com/okou-ai/okou/issues/62173)) ([793ae2b](https://github.com/okou-ai/okou/commit/793ae2b1958589b5cc0ae1f64b447324a1b1c42e))
* **okou-node:** switch reuse digest to blake3 and reuse transfer buffers ([#62146](https://github.com/okou-ai/okou/issues/62146)) ([0e4d2fd](https://github.com/okou-ai/okou/commit/0e4d2fdfe2a210f9580c637d5a9306ce0894ce0c))

## [1.61.2](https://github.com/okou-ai/okou/compare/okou-node-v1.61.1...okou-node-v1.61.2) (2027-01-01)


### Bug Fixes

* **app,node:** explain duplicate agent session names and illustrate unavailable states ([#62127](https://github.com/okou-ai/okou/issues/62127)) ([a463c42](https://github.com/okou-ai/okou/commit/a463c423a375c8411a6e044f1b79b0cdb40b7265))

## [1.61.1](https://github.com/okou-ai/okou/compare/okou-node-v1.61.0...okou-node-v1.61.1) (2027-01-01)


### Bug Fixes

* **okou-node:** make local_desktop pass strict clippy on non-linux ([#62122](https://github.com/okou-ai/okou/issues/62122)) ([9eecdb9](https://github.com/okou-ai/okou/commit/9eecdb9ebc65343c53c0cfc507321f503f330b3f)) [#61853](https://github.com/okou-ai/okou/issues/61853)

## [1.61.0](https://github.com/okou-ai/okou/compare/okou-node-v1.60.2...okou-node-v1.61.0) (2027-01-01)


### Features

* **android:** replace unreachable posix writes with saf writes for svc:fs ([#62099](https://github.com/okou-ai/okou/issues/62099)) ([a7be67e](https://github.com/okou-ai/okou/commit/a7be67ebed903adf32b3ea21c49085739e2db979))

## [1.60.2](https://github.com/okou-ai/okou/compare/okou-node-v1.60.1...okou-node-v1.60.2) (2027-01-01)


### Performance Improvements

* **okou-node:** align svc:fs tree flush policy and fix stream chunking ([#62078](https://github.com/okou-ai/okou/issues/62078)) ([20ba03f](https://github.com/okou-ai/okou/commit/20ba03fd239ea92bd8005615a7b4ace488e65029))

## [1.60.1](https://github.com/okou-ai/okou/compare/okou-node-v1.60.0...okou-node-v1.60.1) (2027-01-01)


### Performance Improvements

* **okou-node:** parallelize packed reuse batches within cpu and fd limits ([#61867](https://github.com/okou-ai/okou/issues/61867)) ([042d33f](https://github.com/okou-ai/okou/commit/042d33f20c690196c549410bb3f64c8ff679ad0a))

## [1.60.0](https://github.com/okou-ai/okou/compare/okou-node-v1.59.2...okou-node-v1.60.0) (2027-01-01)


### Features

* **okou-node:** support android tree transfers and check folder grants once per request ([#61854](https://github.com/okou-ai/okou/issues/61854)) ([a7cbb0b](https://github.com/okou-ai/okou/commit/a7cbb0bcc022223832b6fc86a2fe2652a974ac47))

## [1.59.2](https://github.com/okou-ai/okou/compare/okou-node-v1.59.1...okou-node-v1.59.2) (2027-01-01)


### Refactoring

* remove expired deployment compatibility ([#61988](https://github.com/okou-ai/okou/issues/61988)) ([274cfec](https://github.com/okou-ai/okou/commit/274cfec84332bcc70f3c7cbf257e88846ff89950))

## [1.59.1](https://github.com/okou-ai/okou/compare/okou-node-v1.59.0...okou-node-v1.59.1) (2026-12-31)


### Performance Improvements

* **okou-node:** preserve independent file caches after uploads ([#61750](https://github.com/okou-ai/okou/issues/61750)) ([a324b4f](https://github.com/okou-ai/okou/commit/a324b4f7d1cb8b561b98de956475d446199ada46))

## [1.59.0](https://github.com/okou-ai/okou/compare/okou-node-v1.58.7...okou-node-v1.59.0) (2026-12-31)


### Features

* connect active sandboxes for files, commands and loopback ports ([#61900](https://github.com/okou-ai/okou/issues/61900)) ([0ecd0d5](https://github.com/okou-ai/okou/commit/0ecd0d5f22663dc78edcaf688bbeb4afef0407c0))
* manage local agents directly through herdr core ([#61881](https://github.com/okou-ai/okou/issues/61881)) ([08c3b6e](https://github.com/okou-ai/okou/commit/08c3b6e21aea0f4ba450cf374f91d7e94dbb0e71))

## [1.58.7](https://github.com/okou-ai/okou/compare/okou-node-v1.58.6...okou-node-v1.58.7) (2026-12-31)


### Performance Improvements

* **okou-node:** overlap packed source hashing with tree signatures ([#61870](https://github.com/okou-ai/okou/issues/61870)) ([8380bf9](https://github.com/okou-ai/okou/commit/8380bf9b40b232032df759282a378b12e7cf7e7c))

## [1.58.6](https://github.com/okou-ai/okou/compare/okou-node-v1.58.5...okou-node-v1.58.6) (2026-12-31)


### Performance Improvements

* **okou-node:** pipeline large file reads and reduce macos overwrite cpu ([#61861](https://github.com/okou-ai/okou/issues/61861)) ([2dab7a6](https://github.com/okou-ai/okou/commit/2dab7a6496aaee701ed585c019b99d8a1dfe70f2))

## [1.58.5](https://github.com/okou-ai/okou/compare/okou-node-v1.58.4...okou-node-v1.58.5) (2026-12-31)


### Refactoring

* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))
* **okou-node:** give each local agent viewer its own core attachment ([#61858](https://github.com/okou-ai/okou/issues/61858)) ([0f2db25](https://github.com/okou-ai/okou/commit/0f2db25663df1523a4423aa9501d071f109e4e86))

## [1.58.4](https://github.com/okou-ai/okou/compare/okou-node-v1.58.3...okou-node-v1.58.4) (2026-12-31)


### Bug Fixes

* **okou-node:** allow concurrent input to local agent sessions ([#61806](https://github.com/okou-ai/okou/issues/61806)) ([e31083d](https://github.com/okou-ai/okou/commit/e31083d891a88897d69ab2605bda97426f47cd7f))

## [1.58.3](https://github.com/okou-ai/okou/compare/okou-node-v1.58.2...okou-node-v1.58.3) (2026-12-31)


### Performance Improvements

* **okou-node:** pipeline reuse batches and reduce bulk overwrite publish overhead on linux svc:fs ([#61771](https://github.com/okou-ai/okou/issues/61771)) ([84b661a](https://github.com/okou-ai/okou/commit/84b661a120e02b3d48075e069907ded322a8280c))

## [1.58.2](https://github.com/okou-ai/okou/compare/okou-node-v1.58.1...okou-node-v1.58.2) (2026-12-31)


### Bug Fixes

* **okou-node:** preserve sandbox shutdown during tunnel handshakes ([#61662](https://github.com/okou-ai/okou/issues/61662)) ([4f47b46](https://github.com/okou-ai/okou/commit/4f47b464685ae418504137d1231018704e238f40))

## [1.58.1](https://github.com/okou-ai/okou/compare/okou-node-v1.58.0...okou-node-v1.58.1) (2026-12-31)


### Refactoring

* use the existing iroh agent stream for session discovery ([#61761](https://github.com/okou-ai/okou/issues/61761)) ([095cc82](https://github.com/okou-ai/okou/commit/095cc8285d8d01d916e69d12e47948bd16c04568))

## [1.58.0](https://github.com/okou-ai/okou/compare/okou-node-v1.57.6...okou-node-v1.58.0) (2026-12-31)


### Features

* **app:** show live local agent sessions in the workspace sidebar ([#61698](https://github.com/okou-ai/okou/issues/61698)) ([add1344](https://github.com/okou-ai/okou/commit/add13443c75efa5810d1e5f532dbb950e46d99f2))


### Performance Improvements

* **okou-node:** bound open directory file descriptors across svc:fs tree transfers ([#61718](https://github.com/okou-ai/okou/issues/61718)) ([fd9e808](https://github.com/okou-ai/okou/commit/fd9e808b9142ac54571933363bb0ac4244d9233d))
* **okou-node:** fast-path metadata-only updates and small-file reuse in svc:fs tree transfers ([#61717](https://github.com/okou-ai/okou/issues/61717)) ([9cb040c](https://github.com/okou-ai/okou/commit/9cb040c411d8a69c9b5b33c8c0451f965d1cdbc2))

## [1.57.6](https://github.com/okou-ai/okou/compare/okou-node-v1.57.5...okou-node-v1.57.6) (2026-12-31)


### Bug Fixes

* **node:** report local bridge dial failures to the browser ([#61651](https://github.com/okou-ai/okou/issues/61651)) ([12f412b](https://github.com/okou-ai/okou/commit/12f412b1167c4f65b7aa33bcda4282291d1a19b4))


### Performance Improvements

* **okou-node:** reduce macos peak and post-transfer retained memory in svc:fs ([#61707](https://github.com/okou-ai/okou/issues/61707)) ([7b151db](https://github.com/okou-ai/okou/commit/7b151dbeb29529e22e89f5bd26784aa36a6198f2))

## [1.57.5](https://github.com/okou-ai/okou/compare/okou-node-v1.57.4...okou-node-v1.57.5) (2026-12-31)


### Performance Improvements

* **okou-node:** reduce unchanged svc:fs scan and manifest cpu ([#61576](https://github.com/okou-ai/okou/issues/61576)) ([0b04551](https://github.com/okou-ai/okou/commit/0b04551d328422056461f98cee71ebb432d1f1f3))

## [1.57.4](https://github.com/okou-ai/okou/compare/okou-node-v1.57.3...okou-node-v1.57.4) (2026-12-30)


### Refactoring

* **node:** remove eager sandbox relay binding after API rollout ([#61578](https://github.com/okou-ai/okou/issues/61578)) ([dc37887](https://github.com/okou-ai/okou/commit/dc378871abef88d1925aebfe92945c4bc59810f8)) [#60655](https://github.com/okou-ai/okou/issues/60655)

## [1.57.3](https://github.com/okou-ai/okou/compare/okou-node-v1.57.2...okou-node-v1.57.3) (2026-12-30)


### Performance Improvements

* **okou-node:** add adaptive block reuse for modified svc:fs transfers ([#61523](https://github.com/okou-ai/okou/issues/61523)) ([2ebc258](https://github.com/okou-ai/okou/commit/2ebc258348e6518a7439bfa5ba8ea13eca2f122d))

## [1.57.2](https://github.com/okou-ai/okou/compare/okou-node-v1.57.1...okou-node-v1.57.2) (2026-12-30)


### Performance Improvements

* **okou-node:** batch linux overwrite writeback in svc:fs tree transfers ([#61502](https://github.com/okou-ai/okou/issues/61502)) ([9a7c2d7](https://github.com/okou-ai/okou/commit/9a7c2d74018f43ea0b7fcfbb41ab5cf11deed470))

## [1.57.1](https://github.com/okou-ai/okou/compare/okou-node-v1.57.0...okou-node-v1.57.1) (2026-12-30)


### Performance Improvements

* **okou-node:** compress large file streams over svc:fs ([#61440](https://github.com/okou-ai/okou/issues/61440)) ([653d422](https://github.com/okou-ai/okou/commit/653d42249dc5fca435e355c9865d4c061cb9e835))
* **okou-node:** reduce metadata and manifest work on unchanged trees ([#61441](https://github.com/okou-ai/okou/issues/61441)) ([ebe6ad8](https://github.com/okou-ai/okou/commit/ebe6ad8c9b665771fc7aee68087f245e6c80794e))

## [1.57.0](https://github.com/okou-ai/okou/compare/okou-node-v1.56.5...okou-node-v1.57.0) (2026-12-30)


### Features

* **okou-node:** recover and auto-update managed services on abnormal failures ([#61347](https://github.com/okou-ai/okou/issues/61347)) ([e2b4ecd](https://github.com/okou-ai/okou/commit/e2b4ecd94bc07f479f0fccb1bd74aaef5b96252d))


### Performance Improvements

* **okou-node:** batch macOS APFS sync in svc:fs tree transfers ([#61435](https://github.com/okou-ai/okou/issues/61435)) ([523633d](https://github.com/okou-ai/okou/commit/523633d52c4e2034c9c135e09f84f1d996924e6e))

## [1.56.5](https://github.com/okou-ai/okou/compare/okou-node-v1.56.4...okou-node-v1.56.5) (2026-12-30)


### Bug Fixes

* **node-tunnel:** correlate live diagnostics dial failures with sandbox relay state ([#61424](https://github.com/okou-ai/okou/issues/61424)) ([0e55aba](https://github.com/okou-ai/okou/commit/0e55aba3b047f9e31cb2ce1580ed63217b378ee9))

## [1.56.4](https://github.com/okou-ai/okou/compare/okou-node-v1.56.3...okou-node-v1.56.4) (2026-12-30)


### Refactoring

* **okou-node:** remove legacy iroh key cleanup at startup ([#61354](https://github.com/okou-ai/okou/issues/61354)) ([08e01e9](https://github.com/okou-ai/okou/commit/08e01e935db00fbd6422fec0a725a69c7d3142a8))

## [1.56.3](https://github.com/okou-ai/okou/compare/okou-node-v1.56.2...okou-node-v1.56.3) (2026-12-30)


### Performance Improvements

* **okou-node:** reduce remote memory retained after svc:fs directory transfers ([#61342](https://github.com/okou-ai/okou/issues/61342)) ([019396d](https://github.com/okou-ai/okou/commit/019396dd86e7b428967d88aec91cfa368488e3ed))

## [1.56.2](https://github.com/okou-ai/okou/compare/okou-node-v1.56.1...okou-node-v1.56.2) (2026-12-30)


### Performance Improvements

* **okou-node:** budget tree manifest windows by pinned directories ([#61248](https://github.com/okou-ai/okou/issues/61248)) ([577a9df](https://github.com/okou-ai/okou/commit/577a9df25b8d56294c06df5762b9cb9401448afb))

## [1.56.1](https://github.com/okou-ai/okou/compare/okou-node-v1.56.0...okou-node-v1.56.1) (2026-12-30)


### Refactoring

* **node:** require endpoint registration for device hosts ([#61197](https://github.com/okou-ai/okou/issues/61197)) ([707a651](https://github.com/okou-ai/okou/commit/707a6511cbe4a1032c5220d7a9fe38b73e7fa6b5))

## [1.56.0](https://github.com/okou-ai/okou/compare/okou-node-v1.55.0...okou-node-v1.56.0) (2026-12-29)


### Features

* **app:** show paired agent sessions above the home composer ([#60981](https://github.com/okou-ai/okou/issues/60981)) ([00c6802](https://github.com/okou-ai/okou/commit/00c6802eb88d2f0ee6152eb3c98d5777a3e38b1d))
* install local coding agents from the computer panel ([#61163](https://github.com/okou-ai/okou/issues/61163)) ([70143cc](https://github.com/okou-ai/okou/commit/70143ccf273a643b39c88bf01798fc6905dc9462))
* **node:** bind device registrations to the live iroh endpoint ([#61164](https://github.com/okou-ai/okou/issues/61164)) ([b697908](https://github.com/okou-ai/okou/commit/b697908e163b89ad35be51c463e8edd7bdd44d17))


### Performance Improvements

* **okou-node:** batch linux writeback for new tree files ([#61183](https://github.com/okou-ai/okou/issues/61183)) ([f4e0f09](https://github.com/okou-ai/okou/commit/f4e0f09ed18e50ffbb4caf58a423b02b818974a7))

## [1.55.0](https://github.com/okou-ai/okou/compare/okou-node-v1.54.2...okou-node-v1.55.0) (2026-12-29)


### Features

* **mcp:** guide new hosts through okou-node login and install ([#61010](https://github.com/okou-ai/okou/issues/61010)) ([9824bba](https://github.com/okou-ai/okou/commit/9824bba0abd3b281dbc08f1642353c1693eb7dab))


### Performance Improvements

* **okou-node:** compact tree metadata and reduce batch round trips ([#60967](https://github.com/okou-ai/okou/issues/60967)) ([6e298c9](https://github.com/okou-ai/okou/commit/6e298c92e9f0687b896f5b6fe939fd7ff22ef26e))

## [1.54.2](https://github.com/okou-ai/okou/compare/okou-node-v1.54.1...okou-node-v1.54.2) (2026-12-29)


### Bug Fixes

* **okou-node:** launch interactive agents without injecting hooks ([#60881](https://github.com/okou-ai/okou/issues/60881)) ([e977a81](https://github.com/okou-ai/okou/commit/e977a81cac6d8a77536395105bdb3a2c229aba61))

## [1.54.1](https://github.com/okou-ai/okou/compare/okou-node-v1.54.0...okou-node-v1.54.1) (2026-12-29)


### Bug Fixes

* **okou-node:** reject nonempty files that report zero length on read ([#60875](https://github.com/okou-ai/okou/issues/60875)) ([1bd143b](https://github.com/okou-ai/okou/commit/1bd143b0a2b606a9de8a5f3f571f9954baf5a84e))

## [1.54.0](https://github.com/okou-ai/okou/compare/okou-node-v1.53.1...okou-node-v1.54.0) (2026-12-29)


### Features

* **okou-node:** batch directory transfers and compare svc:fs with rsync in the cli ([#60753](https://github.com/okou-ai/okou/issues/60753)) ([5646080](https://github.com/okou-ai/okou/commit/564608099ea4f065df612d1dec0bab806f509b5d))

## [1.53.1](https://github.com/okou-ai/okou/compare/okou-node-v1.53.0...okou-node-v1.53.1) (2026-12-29)


### Bug Fixes

* keep the privacy screen active during remote desktop handoff ([#60541](https://github.com/okou-ai/okou/issues/60541)) ([c57cca3](https://github.com/okou-ai/okou/commit/c57cca3188b6d281d6c75a80a2efc3ca3f2daa03))

## [1.53.0](https://github.com/okou-ai/okou/compare/okou-node-v1.52.0...okou-node-v1.53.0) (2026-12-28)


### Features

* **okou-node:** stream regular files over svc:fs in both directions ([#60589](https://github.com/okou-ai/okou/issues/60589)) ([ea15c9e](https://github.com/okou-ai/okou/commit/ea15c9e4df64ae09a49650da61e28222005a66e4))

## [1.52.0](https://github.com/okou-ai/okou/compare/okou-node-v1.51.3...okou-node-v1.52.0) (2026-12-28)


### Features

* connect mcp agents to approved devices and connector apis ([#60711](https://github.com/okou-ai/okou/issues/60711)) ([1db3620](https://github.com/okou-ai/okou/commit/1db3620bb67fb2f8c3689cdef587913e809c7d80))

## [1.51.3](https://github.com/okou-ai/okou/compare/okou-node-v1.51.2...okou-node-v1.51.3) (2026-12-28)


### Performance Improvements

* **node:** start sandbox relays on the first remote dial ([#60637](https://github.com/okou-ai/okou/issues/60637)) ([a54ef21](https://github.com/okou-ai/okou/commit/a54ef21fa5a073c0bad801bcf7203acf54b6c368))

## [1.51.2](https://github.com/okou-ai/okou/compare/okou-node-v1.51.1...okou-node-v1.51.2) (2026-12-28)


### Performance Improvements

* **okou-node:** reuse android directory snapshots across pages ([#60538](https://github.com/okou-ai/okou/issues/60538)) ([ddc944b](https://github.com/okou-ai/okou/commit/ddc944bdbf37650533a0cb8be321ca039b771402))

## [1.51.1](https://github.com/okou-ai/okou/compare/okou-node-v1.51.0...okou-node-v1.51.1) (2026-12-28)


### Bug Fixes

* **node:** refresh stale run diagnostics publications once ([#60489](https://github.com/okou-ai/okou/issues/60489)) ([6e0c406](https://github.com/okou-ai/okou/commit/6e0c4062c2101a9eab2b9a8ec20531dc4abff619))
* **release:** track node tool inputs and enforce configured release dependencies ([#60527](https://github.com/okou-ai/okou/issues/60527)) ([7eec839](https://github.com/okou-ai/okou/commit/7eec8395b1c87a931fc136ac93c4fd256648a828))

## [1.51.0](https://github.com/okou-ai/okou/compare/okou-node-v1.50.0...okou-node-v1.51.0) (2026-12-28)


### Features

* **node:** add portable file management to the v3 file service ([#60242](https://github.com/okou-ai/okou/issues/60242)) ([9f5f2b5](https://github.com/okou-ai/okou/commit/9f5f2b5954348e60e5d5e21087928d9ecd1d6095))

## [1.50.0](https://github.com/okou-ai/okou/compare/okou-node-v1.49.4...okou-node-v1.50.0) (2026-12-28)


### Features

* open local coding agents from the device panel ([#60333](https://github.com/okou-ai/okou/issues/60333)) ([8e37dba](https://github.com/okou-ai/okou/commit/8e37dba992b3cd4fcf68e9ee0478399b7d7dc1f5))

## [1.49.4](https://github.com/okou-ai/okou/compare/okou-node-v1.49.3...okou-node-v1.49.4) (2026-12-27)


### Bug Fixes

* **node:** keep the activity log writable under a restrictive umask ([#60324](https://github.com/okou-ai/okou/issues/60324)) ([4c2fc6d](https://github.com/okou-ai/okou/commit/4c2fc6d9d32e41f54e0008a1627e5a1a5cfef0bb))

## [1.49.3](https://github.com/okou-ai/okou/compare/okou-node-v1.49.2...okou-node-v1.49.3) (2026-12-27)


### Refactoring

* **node:** unify file service behavior across desktop and android ([#60116](https://github.com/okou-ai/okou/issues/60116)) ([6091b5a](https://github.com/okou-ai/okou/commit/6091b5a4fdf642ad7de0e56d12814f716f882a03))

## [1.49.2](https://github.com/okou-ai/okou/compare/okou-node-v1.49.1...okou-node-v1.49.2) (2026-12-26)


### Bug Fixes

* **node:** share file search and ranking across desktop and android ([#60022](https://github.com/okou-ai/okou/issues/60022)) ([1dda8fd](https://github.com/okou-ai/okou/commit/1dda8fdefc4a6680f6c428692f0dc97addec6cd7))
* **okou-node:** use ephemeral iroh identity and remove legacy key files ([#60059](https://github.com/okou-ai/okou/issues/60059)) ([e4101f7](https://github.com/okou-ai/okou/commit/e4101f7d67f4e266c33565de71d25b88dacd5d82))


### Refactoring

* **okou-node:** share svc:fs request handling across desktop and android ([#59975](https://github.com/okou-ai/okou/issues/59975)) ([69eea00](https://github.com/okou-ai/okou/commit/69eea00fc45745647b0f92751e24e449291344c9))

## [1.49.1](https://github.com/okou-ai/okou/compare/okou-node-v1.49.0...okou-node-v1.49.1) (2026-12-26)


### Refactoring

* **local-agent:** remove legacy hook-based local-agent stack ([#59744](https://github.com/okou-ai/okou/issues/59744)) ([585b8cd](https://github.com/okou-ai/okou/commit/585b8cd4b28e52eb8fa80f13b2d99f548057ac44))

## [1.49.0](https://github.com/okou-ai/okou/compare/okou-node-v1.48.1...okou-node-v1.49.0) (2026-12-26)


### Features

* **android:** share selected phone folders through the node file service ([#59825](https://github.com/okou-ai/okou/issues/59825)) ([73164d1](https://github.com/okou-ai/okou/commit/73164d12517587d65879433fcc4dc0a140a8432f))

## [1.48.1](https://github.com/okou-ai/okou/compare/okou-node-v1.48.0...okou-node-v1.48.1) (2026-12-25)


### Bug Fixes

* **okou-node:** acquire exec job directory lease before http upgrade ([#59733](https://github.com/okou-ai/okou/issues/59733)) ([b822afa](https://github.com/okou-ai/okou/commit/b822afae81b6e98fa6fe601d8427b4561f6f209e))

## [1.48.0](https://github.com/okou-ai/okou/compare/okou-node-v1.47.0...okou-node-v1.48.0) (2026-12-25)


### Features

* **desktop:** add privacy screens to remote mac sessions ([#59630](https://github.com/okou-ai/okou/issues/59630)) ([9741e50](https://github.com/okou-ai/okou/commit/9741e50feb0be3040e0348cd41d36cb0e2be0632))

## [1.47.0](https://github.com/okou-ai/okou/compare/okou-node-v1.46.3...okou-node-v1.47.0) (2026-12-25)


### Features

* **remote:** wire svc:local-agent ls, read, and approvals to okou remote ([#59592](https://github.com/okou-ai/okou/issues/59592)) ([9544a37](https://github.com/okou-ai/okou/commit/9544a3747f207019e1ad2e2a2acbc412af1c5b79))

## [1.46.3](https://github.com/okou-ai/okou/compare/okou-node-v1.46.2...okou-node-v1.46.3) (2026-12-25)


### Bug Fixes

* **okou-node:** remove 15s local-agent hooks polling and isolate accept loop ([#59613](https://github.com/okou-ai/okou/issues/59613)) ([1ce098f](https://github.com/okou-ai/okou/commit/1ce098fea08d0606a1b327d05c36216e88f154bb)) [#59590](https://github.com/okou-ai/okou/issues/59590)

## [1.46.2](https://github.com/okou-ai/okou/compare/okou-node-v1.46.1...okou-node-v1.46.2) (2026-12-25)


### Bug Fixes

* **platform:** refine local panel agent lifecycle, subscriptions, and ui primitives ([#59468](https://github.com/okou-ai/okou/issues/59468)) ([8c43267](https://github.com/okou-ai/okou/commit/8c4326756c2ae5c5e90367e6c1c9c13aad624254))

## [1.46.1](https://github.com/okou-ai/okou/compare/okou-node-v1.46.0...okou-node-v1.46.1) (2026-12-25)


### Bug Fixes

* **local-agent:** fix claude, codex and antigravity hooks, status and approvals ([#59512](https://github.com/okou-ai/okou/issues/59512)) ([ec40150](https://github.com/okou-ai/okou/commit/ec4015036d21f2ecf7d1dba4dec064411f671c6e))

## [1.46.0](https://github.com/okou-ai/okou/compare/okou-node-v1.45.0...okou-node-v1.46.0) (2026-12-24)


### Features

* **node,desktop,app:** manage local coding agent hooks in desktop and tailor web hints ([#59508](https://github.com/okou-ai/okou/issues/59508)) ([5f02c23](https://github.com/okou-ai/okou/commit/5f02c2340188bfff37b5519c27d8301f77653419))


### Bug Fixes

* **okou-node:** brace shell variables before non-ASCII bytes in install.sh ([#59496](https://github.com/okou-ai/okou/issues/59496)) ([644a737](https://github.com/okou-ai/okou/commit/644a737992ffb9d8c7a1a26290bb1e1c0305803d))

## [1.45.0](https://github.com/okou-ai/okou/compare/okou-node-v1.44.1...okou-node-v1.45.0) (2026-12-24)


### Features

* add svc:local-agent and local panel coding agent status and approvals ([#59411](https://github.com/okou-ai/okou/issues/59411)) ([945e959](https://github.com/okou-ai/okou/commit/945e959145ee75cf48a445d5e6e954ea2ecb4b11))


### Bug Fixes

* **okou-node:** expand tilde home paths across fs, git, terminal, and exec ([#59384](https://github.com/okou-ai/okou/issues/59384)) ([8030d0b](https://github.com/okou-ai/okou/commit/8030d0b5b8a20187c3c01f7e506706db14c4e125))

## [1.44.1](https://github.com/okou-ai/okou/compare/okou-node-v1.44.0...okou-node-v1.44.1) (2026-12-24)


### Bug Fixes

* **app:** show the active harness version in technical run stats ([#59231](https://github.com/okou-ai/okou/issues/59231)) ([580bdae](https://github.com/okou-ai/okou/commit/580bdaed248a90f10587552b13af731cbb42f057))

## [1.44.0](https://github.com/okou-ai/okou/compare/okou-node-v1.43.0...okou-node-v1.44.0) (2026-12-23)


### Features

* show git line changes in project sidebar rows ([#59081](https://github.com/okou-ai/okou/issues/59081)) ([b2ffcd1](https://github.com/okou-ai/okou/commit/b2ffcd10dd4400a6ee4534e1aff9a763f1f9e403))

## [1.43.0](https://github.com/okou-ai/okou/compare/okou-node-v1.42.1...okou-node-v1.43.0) (2026-12-23)


### Features

* review local project git changes over the node filesystem ([#58816](https://github.com/okou-ai/okou/issues/58816)) ([b3c9e6a](https://github.com/okou-ai/okou/commit/b3c9e6a4d6cef3a53cfcd215710d1a8f9fc3bbf3))


### Bug Fixes

* **okou-node:** check login guidance in the signed launch agent smoke test ([#58994](https://github.com/okou-ai/okou/issues/58994)) ([ca2ef15](https://github.com/okou-ai/okou/commit/ca2ef15944705b2484eccf371f3c9db4be19c7a1))

## [1.42.1](https://github.com/okou-ai/okou/compare/okou-node-v1.42.0...okou-node-v1.42.1) (2026-12-23)


### Bug Fixes

* keep node subscriptions alive across ably token renewal failures ([#58939](https://github.com/okou-ai/okou/issues/58939)) ([bc06c14](https://github.com/okou-ai/okou/commit/bc06c14702d44e5988086ae2685b716990fe8065))

## [1.42.0](https://github.com/okou-ai/okou/compare/okou-node-v1.41.0...okou-node-v1.42.0) (2026-12-23)


### Features

* **node:** guide desktop and cli users from installation to first connection ([#58831](https://github.com/okou-ai/okou/issues/58831)) ([21cae42](https://github.com/okou-ai/okou/commit/21cae42691c4c88b4cec3d8f6dee9c489cc8c847))

## [1.41.0](https://github.com/okou-ai/okou/compare/okou-node-v1.40.0...okou-node-v1.41.0) (2026-12-23)


### Features

* **desktop:** show a live dashboard and an overview in computers ([#58847](https://github.com/okou-ai/okou/issues/58847)) ([7964e42](https://github.com/okou-ai/okou/commit/7964e420b4bfa4cf586646d1e3fd10003ac2f9df))


### Bug Fixes

* **desktop:** connect bundled and Web Store Chrome extensions to the same host ([#58837](https://github.com/okou-ai/okou/issues/58837)) ([24928ec](https://github.com/okou-ai/okou/commit/24928ec9f5b6c4b3f06a39daba4a535b5ea0a89e))

## [1.40.0](https://github.com/okou-ai/okou/compare/okou-node-v1.39.2...okou-node-v1.40.0) (2026-12-23)


### Features

* **android:** wire embedded node host jni bridge, kotlin bindings and session runtime ([#58702](https://github.com/okou-ai/okou/issues/58702)) ([7ceb446](https://github.com/okou-ai/okou/commit/7ceb446b52ab541a2d1aea3e0422f057803b6ca8))


### Refactoring

* **node:** retire the worker probe and scope interactive stream grants ([#58795](https://github.com/okou-ai/okou/issues/58795)) ([902276c](https://github.com/okou-ai/okou/commit/902276cbd3042817cd44cca952cc1809543930ff))

## [1.39.2](https://github.com/okou-ai/okou/compare/okou-node-v1.39.1...okou-node-v1.39.2) (2026-12-22)


### Bug Fixes

* **android:** use bundled webpki roots for iroh relay connections ([#58588](https://github.com/okou-ai/okou/issues/58588)) ([13d866a](https://github.com/okou-ai/okou/commit/13d866a0b05e6fd21a139054c1a5f5861dfc311e))

## [1.39.1](https://github.com/okou-ai/okou/compare/okou-node-v1.39.0...okou-node-v1.39.1) (2026-12-22)


### Refactoring

* **node:** share v3 host handlers and retire exact tcp grants ([#58516](https://github.com/okou-ai/okou/issues/58516)) ([ff793af](https://github.com/okou-ai/okou/commit/ff793af32b67b44b2054fcf2c6e203ce2fbd8f77))

## [1.39.0](https://github.com/okou-ai/okou/compare/okou-node-v1.38.0...okou-node-v1.39.0) (2026-12-22)


### Features

* **desktop:** name new chrome tab groups after the task ([#58544](https://github.com/okou-ai/okou/issues/58544)) ([8bf6592](https://github.com/okou-ai/okou/commit/8bf6592b68ddb792d1b0c1b59321a9708e02c79a))

## [1.38.0](https://github.com/okou-ai/okou/compare/okou-node-v1.37.1...okou-node-v1.38.0) (2026-12-22)


### Features

* **desktop:** add scoped chrome actions and file transfers ([#58434](https://github.com/okou-ai/okou/issues/58434)) ([83126ff](https://github.com/okou-ai/okou/commit/83126ff52616ae1a35e4669333304a2c9176ce91))


### Refactoring

* **node:** switch hosts and thread pipes to the shared v3 protocol ([#58455](https://github.com/okou-ai/okou/issues/58455)) ([09d1e28](https://github.com/okou-ai/okou/commit/09d1e28a7c60460659813a0cbd210a29de40ec13))

## [1.37.1](https://github.com/okou-ai/okou/compare/okou-node-v1.37.0...okou-node-v1.37.1) (2026-12-22)


### Refactoring

* **node:** share the host runtime and prepare v3 network grants ([#58373](https://github.com/okou-ai/okou/issues/58373)) ([60c4cb4](https://github.com/okou-ai/okou/commit/60c4cb40e7b4109ffee3f9e0b03e8ae20a9cce7a))

## [1.37.0](https://github.com/okou-ai/okou/compare/okou-node-v1.36.0...okou-node-v1.37.0) (2026-12-22)


### Features

* **android:** share one iroh library between the viewer and embedded node ([#58331](https://github.com/okou-ai/okou/issues/58331)) ([4665a14](https://github.com/okou-ai/okou/commit/4665a1418f6df7444f8c0584050b9d2ffcb05f8e))
* switch displays in live remote desktop sessions ([#58294](https://github.com/okou-ai/okou/issues/58294)) ([af57176](https://github.com/okou-ai/okou/commit/af571769e2510e3222a4be8b5cc419a45743a78c))

## [1.36.0](https://github.com/okou-ai/okou/compare/okou-node-v1.35.0...okou-node-v1.36.0) (2026-12-22)


### Features

* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))


### Bug Fixes

* **okou-node:** release both instance locks on drop ([#58307](https://github.com/okou-ai/okou/issues/58307)) ([2660759](https://github.com/okou-ai/okou/commit/26607590df93b63f8f3099725c07f0cc21a56494))

## [1.35.0](https://github.com/okou-ai/okou/compare/okou-node-v1.34.2...okou-node-v1.35.0) (2026-12-21)


### Features

* **okou-node:** add a restricted in-process host for android ([#58252](https://github.com/okou-ai/okou/issues/58252)) ([0d709cd](https://github.com/okou-ai/okou/commit/0d709cdf08f71f54b598c9e14cecdce1f36bd2b9))


### Bug Fixes

* isolate thread host failures and defer background diagnostics ([#58287](https://github.com/okou-ai/okou/issues/58287)) ([6cd696c](https://github.com/okou-ai/okou/commit/6cd696c5f7da752b169db462c53169dfc2ee35c6))
* **node:** restore the shell for viewers joining full-screen terminals ([#58296](https://github.com/okou-ai/okou/issues/58296)) ([95ec366](https://github.com/okou-ai/okou/commit/95ec36663cf80cdc0f2b8cf7292cfc284e12af88))


### Refactoring

* **node:** replace host polling with permission, session and output events ([#58115](https://github.com/okou-ai/okou/issues/58115)) ([b36b68b](https://github.com/okou-ai/okou/commit/b36b68bd48f627edd0a32455d1c4fc34e91e75d0))

## [1.34.2](https://github.com/okou-ai/okou/compare/okou-node-v1.34.1...okou-node-v1.34.2) (2026-12-21)


### Bug Fixes

* keep Thread Node Ably token exchanges out of connector auth ([#58157](https://github.com/okou-ai/okou/issues/58157)) ([2f3fbfb](https://github.com/okou-ai/okou/commit/2f3fbfb21909f6880d07b68897a772c2b9a3e147))
* **okou-node:** bound direct addresses and host names during registration ([#58139](https://github.com/okou-ai/okou/issues/58139)) ([58fe3d8](https://github.com/okou-ai/okou/commit/58fe3d85fbb17a4a0a58221dba484517ce1cd1d0))


### Refactoring

* retire sandbox leases in favor of thread nodes (release 3) ([#58031](https://github.com/okou-ai/okou/issues/58031)) ([61248bf](https://github.com/okou-ai/okou/commit/61248bfc57630dee400d2b10203dc68bf62e9ce0))

## [1.34.1](https://github.com/okou-ai/okou/compare/okou-node-v1.34.0...okou-node-v1.34.1) (2026-12-21)


### Refactoring

* replace node lifecycle and idle address polling with events ([#58032](https://github.com/okou-ai/okou/issues/58032)) ([e60203f](https://github.com/okou-ai/okou/commit/e60203f1287ca1d3f4821a5b3522af5408ed9cc0))

## [1.34.0](https://github.com/okou-ai/okou/compare/okou-node-v1.33.3...okou-node-v1.34.0) (2026-12-20)


### Features

* connect sandbox services through run-owned thread nodes ([#58002](https://github.com/okou-ai/okou/issues/58002)) ([99e338e](https://github.com/okou-ai/okou/commit/99e338ebcffa77a1daaa6a29f7ff26d1d6743abe))


### Refactoring

* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))

## [1.33.3](https://github.com/okou-ai/okou/compare/okou-node-v1.33.2...okou-node-v1.33.3) (2026-12-20)


### Refactoring

* retire legacy device access and simplify tunnel streams and skill parsing ([#57897](https://github.com/okou-ai/okou/issues/57897)) ([081268e](https://github.com/okou-ai/okou/commit/081268e6bde6a009acddcb6236840ca2085b319e))

## [1.33.2](https://github.com/okou-ai/okou/compare/okou-node-v1.33.1...okou-node-v1.33.2) (2026-12-20)


### Bug Fixes

* **tunnel:** bound local websocket buffers for the quic bridge ([#57892](https://github.com/okou-ai/okou/issues/57892)) ([8d8fb6a](https://github.com/okou-ai/okou/commit/8d8fb6a0ef72bf7b9efc34e6c003aeb57b126fb9))

## [1.33.1](https://github.com/okou-ai/okou/compare/okou-node-v1.33.0...okou-node-v1.33.1) (2026-12-19)


### Refactoring

* **node:** make tunnel v3 the only transport ([#57767](https://github.com/okou-ai/okou/issues/57767)) ([48c9af8](https://github.com/okou-ai/okou/commit/48c9af8ece6abbfaae13172686da0d2495260c80))

## [1.33.0](https://github.com/okou-ai/okou/compare/okou-node-v1.32.2...okou-node-v1.33.0) (2026-12-19)


### Features

* **tunnel:** bridge chrome v3 control sessions through local iroh ([#57739](https://github.com/okou-ai/okou/issues/57739)) ([216ae76](https://github.com/okou-ai/okou/commit/216ae76f69468b8772dc95b300482b659e3e96a1))


### Performance Improvements

* **node:** pace v3 desktop capture using the selected iroh path ([#57744](https://github.com/okou-ai/okou/issues/57744)) ([8112420](https://github.com/okou-ai/okou/commit/8112420d09ff728ffce6c3aef23574c9d59b6d15))

## [1.32.2](https://github.com/okou-ai/okou/compare/okou-node-v1.32.1...okou-node-v1.32.2) (2026-12-18)


### Bug Fixes

* **node:** close revoked v3 sessions by member and service ([#57662](https://github.com/okou-ai/okou/issues/57662)) ([316f6da](https://github.com/okou-ai/okou/commit/316f6da1b14313bd44a784540792c43fa250e65d))
* **node:** keep desktop quic sessions open across relay list changes ([#57661](https://github.com/okou-ai/okou/issues/57661)) ([633d253](https://github.com/okou-ai/okou/commit/633d253c271b1abac8dd9c27c355a7d176f4774c))
* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))

## [1.32.1](https://github.com/okou-ai/okou/compare/okou-node-v1.32.0...okou-node-v1.32.1) (2026-12-18)


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))

## [1.32.0](https://github.com/okou-ai/okou/compare/okou-node-v1.31.2...okou-node-v1.32.0) (2026-12-18)


### Features

* **node:** use ably presence and api pairing for tunnel v3 ([#57625](https://github.com/okou-ai/okou/issues/57625)) ([04ead47](https://github.com/okou-ai/okou/commit/04ead47fb8c277a4093b50eceef914dd53b7dfcf))


### Bug Fixes

* **runner:** harden http/1.1 and http/2 across guest builds, guest-agent, and mitm-addon ([#57541](https://github.com/okou-ai/okou/issues/57541)) ([0c02cfd](https://github.com/okou-ai/okou/commit/0c02cfde9d46f72c2b986f6db33ef67a895c91c4))

## [1.31.2](https://github.com/okou-ai/okou/compare/okou-node-v1.31.1...okou-node-v1.31.2) (2026-12-18)


### Bug Fixes

* **remote-desktop:** show live iroh rtt and relay details for tunnel v3 ([#57590](https://github.com/okou-ai/okou/issues/57590)) ([5687e6e](https://github.com/okou-ai/okou/commit/5687e6e09aee691a59209c6d8702a5403a5d5ac4))

## [1.31.1](https://github.com/okou-ai/okou/compare/okou-node-v1.31.0...okou-node-v1.31.1) (2026-12-18)


### Refactoring

* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))

## [1.31.0](https://github.com/okou-ai/okou/compare/okou-node-v1.30.0...okou-node-v1.31.0) (2026-12-18)


### Features

* **node-tunnel:** roll out tunnel v3 beta with bounded quic receive windows ([#57535](https://github.com/okou-ai/okou/issues/57535)) ([cd35707](https://github.com/okou-ai/okou/commit/cd357076dacd029443e1ee174c483858b7813463))

## [1.30.0](https://github.com/okou-ai/okou/compare/okou-node-v1.29.0...okou-node-v1.30.0) (2026-12-18)


### Features

* **okou-node:** switch downloads and manifests to static.okou.io ([#57459](https://github.com/okou-ai/okou/issues/57459)) ([49fdbd5](https://github.com/okou-ai/okou/commit/49fdbd587dc750e65bcf77b4bd1e813aedd47b96))

## [1.29.0](https://github.com/okou-ai/okou/compare/okou-node-v1.28.0...okou-node-v1.29.0) (2026-12-18)


### Features

* **node,desktop:** enable tunnel v3 by default on hosts ([#57432](https://github.com/okou-ai/okou/issues/57432)) ([54cad6f](https://github.com/okou-ai/okou/commit/54cad6f0b06f606bd99a831c01a0adc34e4eeb0f))

## [1.28.0](https://github.com/okou-ai/okou/compare/okou-node-v1.27.1...okou-node-v1.28.0) (2026-12-17)


### Features

* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))

## [1.27.1](https://github.com/okou-ai/okou/compare/okou-node-v1.27.0...okou-node-v1.27.1) (2026-12-17)


### Refactoring

* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))

## [1.27.0](https://github.com/okou-ai/okou/compare/okou-node-v1.26.0...okou-node-v1.27.0) (2026-12-16)


### Features

* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))

## [1.26.0](https://github.com/okou-ai/okou/compare/okou-node-v1.25.0...okou-node-v1.26.0) (2026-12-16)


### Features

* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))

## [1.25.0](https://github.com/okou-ai/okou/compare/okou-node-v1.24.2...okou-node-v1.25.0) (2026-12-16)


### Features

* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))

## [1.24.2](https://github.com/okou-ai/okou/compare/okou-node-v1.24.1...okou-node-v1.24.2) (2026-12-16)


### Bug Fixes

* render linux remote desktop cursors locally ([#56882](https://github.com/okou-ai/okou/issues/56882)) ([537a530](https://github.com/okou-ai/okou/commit/537a53012542646fdce90ad91e911798622516ec))
* stop okou-node on uninstall and restart the managed service on update ([#56892](https://github.com/okou-ai/okou/issues/56892)) ([2798d92](https://github.com/okou-ai/okou/commit/2798d928da4a334e562bb5243650aed9e6bea066))

## [1.24.1](https://github.com/okou-ai/okou/compare/okou-node-v1.24.0...okou-node-v1.24.1) (2026-12-16)


### Bug Fixes

* wake displays and prevent idle sleep during macos and linux remote desktop sessions ([#56821](https://github.com/okou-ai/okou/issues/56821)) ([a253369](https://github.com/okou-ai/okou/commit/a2533693d1b81d2e5ccb672f2191ca9091feadaf))

## [1.24.0](https://github.com/okou-ai/okou/compare/okou-node-v1.23.1...okou-node-v1.24.0) (2026-12-16)


### Features

* move node presence, wakes and signaling to pipe durable objects ([#56820](https://github.com/okou-ai/okou/issues/56820)) ([ad4793b](https://github.com/okou-ai/okou/commit/ad4793b06a1b48fc3092b90fd1b74d81337d6bf7))

## [1.23.1](https://github.com/okou-ai/okou/compare/okou-node-v1.23.0...okou-node-v1.23.1) (2026-12-16)


### Refactoring

* remove legacy node feature gates and jpeg from remote desktop ([#56818](https://github.com/okou-ai/okou/issues/56818)) ([2487e93](https://github.com/okou-ai/okou/commit/2487e93db40aec2b96072d41fe7f50600038a29b))

## [1.23.0](https://github.com/okou-ai/okou/compare/okou-node-v1.22.0...okou-node-v1.23.0) (2026-12-15)


### Features

* **cli:** support pi delegation and subagent results over svc:agent ([#56795](https://github.com/okou-ai/okou/issues/56795)) ([75984c5](https://github.com/okou-ai/okou/commit/75984c5fcd83257cc0f3d4f7f29d73dd6ca01620))
* share clipboard content over paired desktop sessions ([#56791](https://github.com/okou-ai/okou/issues/56791)) ([02b3beb](https://github.com/okou-ai/okou/commit/02b3beb5ef3459518a628357d30967c4cd8cb3c6))


### Bug Fixes

* launch the signed Okou Node app directly for macOS permissions ([#56802](https://github.com/okou-ai/okou/issues/56802)) ([7763347](https://github.com/okou-ai/okou/commit/776334754410ac66697d5f2d6fae7fb121e1b803))

## [1.22.0](https://github.com/okou-ai/okou/compare/okou-node-v1.21.0...okou-node-v1.22.0) (2026-12-15)


### Features

* add desktop resolution controls, adaptive video bitrate and smoother input ([#56769](https://github.com/okou-ai/okou/issues/56769)) ([321bc77](https://github.com/okou-ai/okou/commit/321bc77ddc76fd149b8a880c35c70593f600d869))

## [1.21.0](https://github.com/okou-ai/okou/compare/okou-node-v1.20.1...okou-node-v1.21.0) (2026-12-15)


### Features

* add okou-node doctor and desktop permission setup for macos and linux ([#56752](https://github.com/okou-ai/okou/issues/56752)) ([57a057c](https://github.com/okou-ai/okou/commit/57a057c4d964ca2eea0a6808d7444e1c10f98a59))
* forward published loopback ports between active sandbox runs ([#56679](https://github.com/okou-ai/okou/issues/56679)) ([785cae6](https://github.com/okou-ai/okou/commit/785cae6a88dbb9dea4845dd3cce36f4509d1bd42))


### Bug Fixes

* start web terminals in the project folder with the configured login shell ([#56761](https://github.com/okou-ai/okou/issues/56761)) ([345fef7](https://github.com/okou-ai/okou/commit/345fef7ae7f662b0fdfb6d0cc9fd422c4475e7a0))

## [1.20.1](https://github.com/okou-ai/okou/compare/okou-node-v1.20.0...okou-node-v1.20.1) (2026-12-15)


### Bug Fixes

* **okou-node:** bound inherited pipe draining after argv exit ([#56642](https://github.com/okou-ai/okou/issues/56642)) ([6cb902b](https://github.com/okou-ai/okou/commit/6cb902b0e50c1976adc0f3787febd4c1713f5473))
* **okou-node:** enforce argv timeouts while output is blocked ([#56641](https://github.com/okou-ai/okou/issues/56641)) ([29d7d07](https://github.com/okou-ai/okou/commit/29d7d07168a64ff93cc7faf1dd4ed459c2c5ab1a))
* **okou-node:** prevent late workspace scans from replacing newer search results ([#56640](https://github.com/okou-ai/okou/issues/56640)) ([91499e2](https://github.com/okou-ai/okou/commit/91499e2328a007cab62a814f0a69f2092653f011))
* **okou-node:** retry the service update lock after contention ([#56639](https://github.com/okou-ai/okou/issues/56639)) ([7bb6642](https://github.com/okou-ai/okou/commit/7bb66423ab0e2c417d1654171c4d030d83c55433))
* **okou-node:** run in the foreground in containers without user systemd ([#56665](https://github.com/okou-ai/okou/issues/56665)) ([e47d4a4](https://github.com/okou-ai/okou/commit/e47d4a45185c227bf86279aa86e34e0eb52b55a0))

## [1.20.0](https://github.com/okou-ai/okou/compare/okou-node-v1.19.2...okou-node-v1.20.0) (2026-12-15)


### Features

* replace novnc with paired remote desktop video streaming ([#56568](https://github.com/okou-ai/okou/issues/56568)) ([7d1bf44](https://github.com/okou-ai/okou/commit/7d1bf445310c04f3c7b948b705977f872e484c4c))

## [1.19.2](https://github.com/okou-ai/okou/compare/okou-node-v1.19.1...okou-node-v1.19.2) (2026-12-15)


### Bug Fixes

* **okou-node:** share worker caches, refresh rotated keys, and unblock pty input ([#56444](https://github.com/okou-ai/okou/issues/56444)) ([0577099](https://github.com/okou-ai/okou/commit/0577099a81fea6021a8f2714a5eb21d558033ffa))

## [1.19.1](https://github.com/okou-ai/okou/compare/okou-node-v1.19.0...okou-node-v1.19.1) (2026-12-14)


### Performance Improvements

* speed up resource cold starts with realtime signaling and trickle ice ([#56360](https://github.com/okou-ai/okou/issues/56360)) ([24b9d13](https://github.com/okou-ai/okou/commit/24b9d132d5475258c36676377a9215ee0108bc9b))

## [1.19.0](https://github.com/okou-ai/okou/compare/okou-node-v1.18.0...okou-node-v1.19.0) (2026-12-14)


### Features

* use native remote desktop for owners and shared users without vnc fallback ([#56352](https://github.com/okou-ai/okou/issues/56352)) ([448cf03](https://github.com/okou-ai/okou/commit/448cf034a644116b449869c4ea0074b4369cc76a))

## [1.18.0](https://github.com/okou-ai/okou/compare/okou-node-v1.17.2...okou-node-v1.18.0) (2026-12-14)


### Features

* stream native mac and linux desktops over paired node sessions ([#56283](https://github.com/okou-ai/okou/issues/56283)) ([1ac527c](https://github.com/okou-ai/okou/commit/1ac527c7961a08ca243c030cf1a30800d9ecc47e))

## [1.17.2](https://github.com/okou-ai/okou/compare/okou-node-v1.17.1...okou-node-v1.17.2) (2026-12-14)


### Bug Fixes

* **okou-node:** start and verify macos and linux user services on install ([#56254](https://github.com/okou-ai/okou/issues/56254)) ([164d619](https://github.com/okou-ai/okou/commit/164d6198ce4cacbbd291adfb012e036c1ea16408))


### Refactoring

* retire the node tunnel loopback transport ([#56235](https://github.com/okou-ai/okou/issues/56235)) ([a5b4b3f](https://github.com/okou-ai/okou/commit/a5b4b3f1e7af106a7b1d621c974162d1187d1e99))

## [1.17.1](https://github.com/okou-ai/okou/compare/okou-node-v1.17.0...okou-node-v1.17.1) (2026-12-14)


### Bug Fixes

* separate shared device web access from agent permissions ([#56184](https://github.com/okou-ai/okou/issues/56184)) ([593e68e](https://github.com/okou-ai/okou/commit/593e68e3dbe47f6705cbb4c5cdbfc18346cb275e))

## [1.17.0](https://github.com/okou-ai/okou/compare/okou-node-v1.16.0...okou-node-v1.17.0) (2026-12-14)


### Features

* **okou-node:** verify updates and switch service workers without dropping active streams ([#56171](https://github.com/okou-ai/okou/issues/56171)) ([1c87356](https://github.com/okou-ai/okou/commit/1c873569ac0354c5ae2de14c813645a0c338205b))


### Refactoring

* **okou-node:** unify process group lifecycle across exec, shell, and terminal ([#56142](https://github.com/okou-ai/okou/issues/56142)) ([1fb0ef5](https://github.com/okou-ai/okou/commit/1fb0ef5a2e85b8797c63166e6c62cbae5e9e1434))

## [1.16.0](https://github.com/okou-ai/okou/compare/okou-node-v1.15.1...okou-node-v1.16.0) (2026-12-14)


### Features

* open remote terminals and desktops in sidebars ([#56152](https://github.com/okou-ai/okou/issues/56152)) ([aff001a](https://github.com/okou-ai/okou/commit/aff001a376087cd7da56138b48c3c5e56d5ec00a))


### Refactoring

* **okou-node:** centralize yamux client driver and pipe wake dispatch ([#56140](https://github.com/okou-ai/okou/issues/56140)) ([607dfd8](https://github.com/okou-ai/okou/commit/607dfd817557349d298713596267e233dd3e4f57))
* **okou-node:** replace hand-written http/1.1 parser with hyper ([#56145](https://github.com/okou-ai/okou/issues/56145)) ([bb9dcb6](https://github.com/okou-ai/okou/commit/bb9dcb6f7653be935aeffca73f0ea14c9d43d087))

## [1.15.1](https://github.com/okou-ai/okou/compare/okou-node-v1.15.0...okou-node-v1.15.1) (2026-12-13)


### Bug Fixes

* **okou-node:** bound ws drain, outbound open timeout, and pipe wake dedup ring ([#56132](https://github.com/okou-ai/okou/issues/56132)) ([dd7304b](https://github.com/okou-ai/okou/commit/dd7304bfe349ac8047be31b12ba1dd24bec74725))
* **okou-node:** fix ticket refresh, concurrency, lifecycle, and protocol edge cases ([#56115](https://github.com/okou-ai/okou/issues/56115)) ([a8bb82d](https://github.com/okou-ai/okou/commit/a8bb82d9ee5e2804dadf0e87c87a975a616c00be))

## [1.15.0](https://github.com/okou-ai/okou/compare/okou-node-v1.14.0...okou-node-v1.15.0) (2026-12-13)


### Features

* add shared web terminals and direct node tunnels ([#56095](https://github.com/okou-ai/okou/issues/56095)) ([db12e6e](https://github.com/okou-ai/okou/commit/db12e6e25526725623acc09a1d9fed33a8e7960d))
* delegate revocable service-scoped node pipes and enable webrtc in beta ([#56085](https://github.com/okou-ai/okou/issues/56085)) ([26cf15b](https://github.com/okou-ai/okou/commit/26cf15bf054c2ea904d8734c84633cf69b219382))

## [1.14.0](https://github.com/okou-ai/okou/compare/okou-node-v1.13.0...okou-node-v1.14.0) (2026-12-13)


### Features

* **remote:** forward tcp ports to hosts reachable from the device ([#56070](https://github.com/okou-ai/okou/issues/56070)) ([12ca6e1](https://github.com/okou-ai/okou/commit/12ca6e1862e76e67e1f77f9451fac0b1bcad2922))
* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))

## [1.13.0](https://github.com/okou-ai/okou/compare/okou-node-v1.12.0...okou-node-v1.13.0) (2026-12-13)


### Features

* race direct webrtc node tunnels with pipe fallback ([#56059](https://github.com/okou-ai/okou/issues/56059)) ([fc92397](https://github.com/okou-ai/okou/commit/fc92397e6083c8d6df2def2ad299cdeb46b6d9e6))
* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))

## [1.12.0](https://github.com/okou-ai/okou/compare/okou-node-v1.11.0...okou-node-v1.12.0) (2026-12-13)


### Features

* report and display ably latency for remote computers ([#56009](https://github.com/okou-ai/okou/issues/56009)) ([fa90631](https://github.com/okou-ai/okou/commit/fa906317da0b2c1695bbc3355e44946b5fbc917b))

## [1.11.0](https://github.com/okou-ai/okou/compare/okou-node-v1.10.0...okou-node-v1.11.0) (2026-12-13)


### Features

* unify desktop and standalone device hosts under okou-node ([#56002](https://github.com/okou-ai/okou/issues/56002)) ([4573129](https://github.com/okou-ai/okou/commit/457312952c85becc4e02f0fba18c29a4ca71ce48))

## [1.10.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.9.0...okou-gateway-v1.10.0) (2026-12-13)


### Features

* scope gateway access to registered connections and retire standalone remote hosts ([#55955](https://github.com/okou-ai/okou/issues/55955)) ([2066090](https://github.com/okou-ai/okou/commit/20660909a345b88f641fc6f0b76910e3fa99da3b))

## [1.9.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.8.0...okou-gateway-v1.9.0) (2026-12-12)


### Features

* open approved remote desktops in the chat sidebar ([#55881](https://github.com/okou-ai/okou/issues/55881)) ([c1660b9](https://github.com/okou-ai/okou/commit/c1660b91e70afb02bcc3618c3cc0a81cf0de43e6))

## [1.8.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.7.1...okou-gateway-v1.8.0) (2026-12-12)


### Features

* unify node tunnels and publish sandbox services ([#55809](https://github.com/okou-ai/okou/issues/55809)) ([816fe57](https://github.com/okou-ai/okou/commit/816fe57a55e84dbe1c191de8484815197c4270d9))

## [1.7.1](https://github.com/okou-ai/okou/compare/okou-gateway-v1.7.0...okou-gateway-v1.7.1) (2026-12-12)


### Refactoring

* replace custom node tunnel multiplexing with yamux ([#55770](https://github.com/okou-ai/okou/issues/55770)) ([78c028b](https://github.com/okou-ai/okou/commit/78c028b6c9bc53244f9900f352a2b8b4d511d2e4))

## [1.7.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.6.1...okou-gateway-v1.7.0) (2026-12-12)


### Features

* add node tunnel for desktop and gateway access (node tunnel release 1) ([#55727](https://github.com/okou-ai/okou/issues/55727)) ([176b760](https://github.com/okou-ai/okou/commit/176b760605f1e22f5032b51202e9f06937d89716))

## [1.6.1](https://github.com/okou-ai/okou/compare/okou-gateway-v1.6.0...okou-gateway-v1.6.1) (2026-12-11)


### Bug Fixes

* **gateway:** reset inherited mach exception ports in pipe-host ([#55728](https://github.com/okou-ai/okou/issues/55728)) ([f0e7516](https://github.com/okou-ai/okou/commit/f0e751644f92bcf8e667e25f835a7468f91c2308))

## [1.6.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.5.0...okou-gateway-v1.6.0) (2026-12-11)


### Features

* **computer-use:** retire legacy desktop shell and command queue (release 2) ([#55677](https://github.com/okou-ai/okou/issues/55677)) ([129060d](https://github.com/okou-ai/okou/commit/129060d1162910a8ad4bf5052f316de6637dcd2f))

## [1.5.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.4.0...okou-gateway-v1.5.0) (2026-12-11)


### Features

* add remote direct pipe wake and directories over pipe (release 1) ([#55631](https://github.com/okou-ai/okou/issues/55631)) ([c15804d](https://github.com/okou-ai/okou/commit/c15804d4daf619da7422f163c9642ee9a22844ef))

## [1.4.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.3.0...okou-gateway-v1.4.0) (2026-12-10)


### Features

* **runner:** add ephemeral sandbox execution primitives ([#55544](https://github.com/okou-ai/okou/issues/55544)) ([6250b92](https://github.com/okou-ai/okou/commit/6250b92b6edb9de5eabd3e68e62210c9ba2352fe))

## [1.3.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.2.0...okou-gateway-v1.3.0) (2026-12-10)


### Features

* **desktop:** redesign logs with thread sidebar, table, and bottom detail panel ([#55516](https://github.com/okou-ai/okou/issues/55516)) ([3c56d6f](https://github.com/okou-ai/okou/commit/3c56d6f1c90b2a4a338fb93700a2f1a779fb3df6))

## [1.2.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.1.0...okou-gateway-v1.2.0) (2026-12-10)


### Features

* **remote:** unify exec, upload, download, and pipe over okou pipe ([#55431](https://github.com/okou-ai/okou/issues/55431)) ([8fc8676](https://github.com/okou-ai/okou/commit/8fc8676bf5072796e72b8b496a3aa2cbe13c4d91))

## [1.1.0](https://github.com/okou-ai/okou/compare/okou-gateway-v1.0.0...okou-gateway-v1.1.0) (2026-12-09)


### Features

* **desktop:** raise shell session limit with idle lru eviction ([#55309](https://github.com/okou-ai/okou/issues/55309)) ([2cca4e9](https://github.com/okou-ai/okou/commit/2cca4e99dff19ef0dc283a383cc9874515f5aaef))

## [1.0.0](https://github.com/okou-ai/okou/compare/okou-gateway-v0.63.2...okou-gateway-v1.0.0) (2026-12-09)


### ⚠ BREAKING CHANGES

* **gateway:** Existing `okou-gateway` logins must upgrade and re-run `okou-gateway login` to enroll a per-host credential. `POST /api/computer-use/shell/pipes` and `pipe-worker` require v3 role- and port-bound grants (`port`, `clientSig`, `hostSig`) with a 1-hour maximum lifetime, and `pipe-host` reads the signed URL from stdin instead of argv.

### Features

* **gateway:** enforce per-host credentials, active revocation, and hardened pipe grants ([#55135](https://github.com/okou-ai/okou/issues/55135)) ([4cbd34e](https://github.com/okou-ai/okou/commit/4cbd34edb99ea62e0badc0d681244dc0a52c4c6e))

## [0.63.2](https://github.com/okou-ai/okou/compare/okou-gateway-v0.63.1...okou-gateway-v0.63.2) (2026-12-08)


### Refactoring

* **okou-gateway:** own shell session descriptors ([#55116](https://github.com/okou-ai/okou/issues/55116)) ([077f28a](https://github.com/okou-ai/okou/commit/077f28afec3f9f576b50ef572a2426d96da06160))

## [0.63.1](https://github.com/okou-ai/okou/compare/okou-gateway-v0.63.0...okou-gateway-v0.63.1) (2026-12-08)


### Bug Fixes

* **okou-gateway:** pass raw pointer to libc::openpty for macos builds ([#55105](https://github.com/okou-ai/okou/issues/55105)) ([c4bea5e](https://github.com/okou-ai/okou/commit/c4bea5e9d3881b4220825af0b6c010e190f588cb))

## [0.63.0](https://github.com/okou-ai/okou/compare/okou-gateway-v0.62.0...okou-gateway-v0.63.0) (2026-12-08)


### Features

* add okou-gateway device host for linux and macos ([#55073](https://github.com/okou-ai/okou/issues/55073)) ([d0aa00b](https://github.com/okou-ai/okou/commit/d0aa00b012b53e26f9f98652c16e271785f6f38f))
