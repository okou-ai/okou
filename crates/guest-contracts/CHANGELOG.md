# Changelog

## [0.55.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.54.0...guest-contracts-v0.55.0) (2027-01-02)


### Features

* resume grok sessions across home reuse and cold restore ([#62292](https://github.com/okou-ai/okou/issues/62292)) ([3140c57](https://github.com/okou-ai/okou/commit/3140c572ca758f717c7f909119a7d6bff8d0c15f))


### Bug Fixes

* **runner:** isolate grok terminal commands in per-tool cgroups ([#62294](https://github.com/okou-ai/okou/issues/62294)) ([f40ee92](https://github.com/okou-ai/okou/commit/f40ee92a12294df2d210c0eda673eb60318a8952))

## [0.54.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.53.0...guest-contracts-v0.54.0) (2027-01-02)


### Features

* **runner:** run grok as the primary chat agent over acp ([#62253](https://github.com/okou-ai/okou/issues/62253)) ([3e9b50e](https://github.com/okou-ai/okou/commit/3e9b50ef103b2fe40b2ccee76a305d5b3642a5da))

## [0.53.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.11...guest-contracts-v0.53.0) (2027-01-02)


### Features

* **runner:** pin grok build and bind direct cli requests to the run account ([#62171](https://github.com/okou-ai/okou/issues/62171)) ([43f31cc](https://github.com/okou-ai/okou/commit/43f31ccf6f15448259e292337cdb149b4d04037f))

## [0.52.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.10...guest-contracts-v0.52.11) (2027-01-01)

## [0.52.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.9...guest-contracts-v0.52.10) (2026-12-31)


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))

## [0.52.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.8...guest-contracts-v0.52.9) (2026-12-31)


### Bug Fixes

* **runner:** skip real subscription requests for mock codex ([#61716](https://github.com/okou-ai/okou/issues/61716)) ([33d385f](https://github.com/okou-ai/okou/commit/33d385fd7d51514c9c2e648e326c7ef4d54bc4b3))

## [0.52.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.7...guest-contracts-v0.52.8) (2026-12-30)


### Bug Fixes

* **guest-agent:** omit session_source when backing session files are missing ([#61316](https://github.com/okou-ai/okou/issues/61316)) ([2a3e066](https://github.com/okou-ai/okou/commit/2a3e0660fab91941a87df1b3c2abc1a39aef674e))

## [0.52.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.6...guest-contracts-v0.52.7) (2026-12-29)

## [0.52.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.5...guest-contracts-v0.52.6) (2026-12-28)

## [0.52.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.4...guest-contracts-v0.52.5) (2026-12-28)

## [0.52.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.3...guest-contracts-v0.52.4) (2026-12-25)


### Bug Fixes

* **runner:** preserve guest failure diagnostics off home and align terminal logs ([#59669](https://github.com/okou-ai/okou/issues/59669)) ([a637d1f](https://github.com/okou-ai/okou/commit/a637d1f79b641711c700048cd35bc234c704d9a7))

## [0.52.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.2...guest-contracts-v0.52.3) (2026-12-24)

## [0.52.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.1...guest-contracts-v0.52.2) (2026-12-23)


### Refactoring

* **runner:** decouple runtime behavior from network logs ([#59066](https://github.com/okou-ai/okou/issues/59066)) ([c44461b](https://github.com/okou-ai/okou/commit/c44461b513a4e651de7d48ba8d188915f5162da5))

## [0.52.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.52.0...guest-contracts-v0.52.1) (2026-12-23)

## [0.52.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.51.2...guest-contracts-v0.52.0) (2026-12-23)


### Features

* **runner:** report local session migration failure reasons ([#58824](https://github.com/okou-ai/okou/issues/58824)) ([d04bd51](https://github.com/okou-ai/okou/commit/d04bd51ed2ea665f1418d06165f7975d715c99c9))

## [0.51.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.51.1...guest-contracts-v0.51.2) (2026-12-22)


### Performance Improvements

* **runner:** reclaim temporary shared memory files before sandbox reuse ([#58451](https://github.com/okou-ai/okou/issues/58451)) ([35b1e38](https://github.com/okou-ai/okou/commit/35b1e386d560f99a016be6c119d9f5eed68921df))

## [0.51.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.51.0...guest-contracts-v0.51.1) (2026-12-22)

## [0.51.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.50.2...guest-contracts-v0.51.0) (2026-12-22)


### Features

* **runner:** stage sessions on home eviction and upload asynchronously ([#58075](https://github.com/okou-ai/okou/issues/58075)) ([85d4f8e](https://github.com/okou-ai/okou/commit/85d4f8e115b47114932850e4ea211bda32da9349))

## [0.50.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.50.1...guest-contracts-v0.50.2) (2026-12-21)

## [0.50.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.50.0...guest-contracts-v0.50.1) (2026-12-21)


### Bug Fixes

* **runner:** report control heartbeat failures on run completion ([#58129](https://github.com/okou-ai/okou/issues/58129)) ([8bc00e1](https://github.com/okou-ai/okou/commit/8bc00e119d8bd7bf851d60492b507cd08f9e33e3))

## [0.50.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.49.0...guest-contracts-v0.50.0) (2026-12-20)


### Features

* **runner:** restore the previous session in a fresh guest after local reuse misses ([#57998](https://github.com/okou-ai/okou/issues/57998)) ([cfa43e5](https://github.com/okou-ai/okou/commit/cfa43e5f8e08c591248425673d04e647f5532181))

## [0.49.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.48.1...guest-contracts-v0.49.0) (2026-12-20)


### Features

* **runner:** bound uncompressed session backup size limit ([#57946](https://github.com/okou-ai/okou/issues/57946)) ([e776eca](https://github.com/okou-ai/okou/commit/e776eca53321c7e3ed8d25bc88906929bbb37845))

## [0.48.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.48.0...guest-contracts-v0.48.1) (2026-12-20)

## [0.48.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.47.4...guest-contracts-v0.48.0) (2026-12-20)


### Features

* **runner:** export versionless session archives offline ([#57587](https://github.com/okou-ai/okou/issues/57587)) ([28b5eda](https://github.com/okou-ai/okou/commit/28b5eda30ccf064ef786a1361112a228fdc4ed0c))

## [0.47.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.47.3...guest-contracts-v0.47.4) (2026-12-20)


### Refactoring

* **runner:** retire startup template mounts ([#57875](https://github.com/okou-ai/okou/issues/57875)) ([af97cf4](https://github.com/okou-ai/okou/commit/af97cf49bb11b021e84d9dda68a16e32c9c92a76))

## [0.47.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.47.2...guest-contracts-v0.47.3) (2026-12-19)

## [0.47.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.47.1...guest-contracts-v0.47.2) (2026-12-19)


### Bug Fixes

* deliver connector Inner Voice hints without steering the agent ([#57805](https://github.com/okou-ai/okou/issues/57805)) ([a043b27](https://github.com/okou-ai/okou/commit/a043b274fbe1247177fa5942108c29ed377f57eb))


### Refactoring

* unify connector, budget and web image reminders under inner voice ([#57794](https://github.com/okou-ai/okou/issues/57794)) ([4102b98](https://github.com/okou-ai/okou/commit/4102b983fa404f1beea8dd09463305e03b13094b))


### Performance Improvements

* **runner:** deliver guest and runner telemetry directly to axiom ([#57792](https://github.com/okou-ai/okou/issues/57792)) ([5716c0c](https://github.com/okou-ai/okou/commit/5716c0c47eeeb119f6572c2333a6e5fb75fc9409))

## [0.47.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.47.0...guest-contracts-v0.47.1) (2026-12-18)

## [0.47.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.46.1...guest-contracts-v0.47.0) (2026-12-18)


### Features

* **runner:** log bounded oom domain summary in exec operation terminal result ([#57480](https://github.com/okou-ai/okou/issues/57480)) ([a959595](https://github.com/okou-ai/okou/commit/a9595956d12b4964c05b0a794aa65a7581970ef3))

## [0.46.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.46.0...guest-contracts-v0.46.1) (2026-12-17)


### Bug Fixes

* **runner:** defer and classify antigravity local firewall auth failures ([#57352](https://github.com/okou-ai/okou/issues/57352)) ([1b1022b](https://github.com/okou-ai/okou/commit/1b1022bdd1de3e666a2534cb338b2df6838158ec))

## [0.46.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.45.4...guest-contracts-v0.46.0) (2026-12-17)


### Features

* **runner:** recover the current session when the guest home stays full ([#57196](https://github.com/okou-ai/okou/issues/57196)) ([cd07a2b](https://github.com/okou-ai/okou/commit/cd07a2b5c59af83b9b55d7d82aaf208937cf1d3f))

## [0.45.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.45.3...guest-contracts-v0.45.4) (2026-12-16)


### Refactoring

* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))

## [0.45.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.45.2...guest-contracts-v0.45.3) (2026-12-16)


### Refactoring

* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))

## [0.45.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.45.1...guest-contracts-v0.45.2) (2026-12-16)

## [0.45.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.45.0...guest-contracts-v0.45.1) (2026-12-16)


### Refactoring

* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))

## [0.45.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.44.0...guest-contracts-v0.45.0) (2026-12-16)


### Features

* collect claude code subscription usage in sandbox ([#56803](https://github.com/okou-ai/okou/issues/56803)) ([46b48aa](https://github.com/okou-ai/okou/commit/46b48aa8afe28d209206aa19a5b0ddfc9ff38437))

## [0.44.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.43.1...guest-contracts-v0.44.0) (2026-12-15)


### Features

* collect antigravity subscription quota and plan in both sandbox paths ([#56744](https://github.com/okou-ai/okou/issues/56744)) ([ef88132](https://github.com/okou-ai/okou/commit/ef88132b65929bae7287a692543bc8d271123eea))

## [0.43.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.43.0...guest-contracts-v0.43.1) (2026-12-15)


### Bug Fixes

* **guest-contracts:** reject duplicate inline archive paths during preflight ([#56698](https://github.com/okou-ai/okou/issues/56698)) ([dbacfea](https://github.com/okou-ai/okou/commit/dbacfeae5b28e8400c12c9f9241bf465faa33226))


### Refactoring

* **guest:** require the memory root flag on instruction checks ([#56719](https://github.com/okou-ai/okou/issues/56719)) ([d547e9c](https://github.com/okou-ai/okou/commit/d547e9c578ffd75ae9d5bce1b9f89c1706f8357f))
* **runner:** share the guest restore timezone mode across sandbox and guest control ([#56720](https://github.com/okou-ai/okou/issues/56720)) ([87f81de](https://github.com/okou-ai/okou/commit/87f81defc6773ff4082953cfaf95171af17a7554))

## [0.43.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.42.3...guest-contracts-v0.43.0) (2026-12-15)


### Features

* collect codex quota and plan in the running sandbox ([#56281](https://github.com/okou-ai/okou/issues/56281)) ([0c7d3c7](https://github.com/okou-ai/okou/commit/0c7d3c78bb08cfa6ae9509993aa8cca7848d85d6))

## [0.42.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.42.2...guest-contracts-v0.42.3) (2026-12-15)


### Bug Fixes

* **antigravity:** classify unknown model rejections and retain bounded failure evidence ([#56510](https://github.com/okou-ai/okou/issues/56510)) ([49d66ee](https://github.com/okou-ai/okou/commit/49d66ee7cf9edb3d0301143916769a25c1f2e604))

## [0.42.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.42.1...guest-contracts-v0.42.2) (2026-12-15)


### Bug Fixes

* classify antigravity account verification failures ([#56381](https://github.com/okou-ai/okou/issues/56381)) ([8096cdd](https://github.com/okou-ai/okou/commit/8096cdd5c8b246bc6c6b133e1b509220c906eff7))

## [0.42.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.42.0...guest-contracts-v0.42.1) (2026-12-14)

## [0.42.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.41.0...guest-contracts-v0.42.0) (2026-12-13)


### Features

* **guest-agent:** add shared subscription usage helper for codex ([#56082](https://github.com/okou-ai/okou/issues/56082)) ([97e6e6c](https://github.com/okou-ai/okou/commit/97e6e6cb3e77624c566232de2b837767cfd62e2d))

## [0.41.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.40.2...guest-contracts-v0.41.0) (2026-12-13)


### Features

* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))

## [0.40.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.40.1...guest-contracts-v0.40.2) (2026-12-13)

## [0.40.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.40.0...guest-contracts-v0.40.1) (2026-12-13)


### Performance Improvements

* **runner:** reuse unchanged skills across framework switches ([#55975](https://github.com/okou-ai/okou/issues/55975)) ([87432f1](https://github.com/okou-ai/okou/commit/87432f1f49591f7dcd540a794e711f2302a1220b))

## [0.40.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.39.3...guest-contracts-v0.40.0) (2026-12-13)


### Features

* send voice messages directly to gpt-6.3 astra in codex ([#55832](https://github.com/okou-ai/okou/issues/55832)) ([6e98602](https://github.com/okou-ai/okou/commit/6e98602e930eb9fa51ce8f0491afc8b3038fcc1a))

## [0.39.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.39.2...guest-contracts-v0.39.3) (2026-12-12)

## [0.39.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.39.1...guest-contracts-v0.39.2) (2026-12-11)

## [0.39.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.39.0...guest-contracts-v0.39.1) (2026-12-11)

## [0.39.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.38.0...guest-contracts-v0.39.0) (2026-12-11)


### Features

* **runner:** execute ephemeral sandbox tasks ([#55561](https://github.com/okou-ai/okou/issues/55561)) ([adee8a8](https://github.com/okou-ai/okou/commit/adee8a80a4ddfaafe13ad3d7f04869f3c7f9c633))

## [0.38.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.7...guest-contracts-v0.38.0) (2026-12-10)


### Features

* **runner:** add ephemeral sandbox execution primitives ([#55544](https://github.com/okou-ai/okou/issues/55544)) ([6250b92](https://github.com/okou-ai/okou/commit/6250b92b6edb9de5eabd3e68e62210c9ba2352fe))

## [0.37.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.6...guest-contracts-v0.37.7) (2026-12-09)


### Performance Improvements

* **runner:** eliminate host payload copies in guest storage apply via vectored framing ([#55338](https://github.com/okou-ai/okou/issues/55338)) ([525132c](https://github.com/okou-ai/okou/commit/525132c86d3d60615af68fea8dab2ffe53780e20))

## [0.37.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.5...guest-contracts-v0.37.6) (2026-12-09)

## [0.37.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.4...guest-contracts-v0.37.5) (2026-12-09)

## [0.37.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.3...guest-contracts-v0.37.4) (2026-12-09)

## [0.37.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.2...guest-contracts-v0.37.3) (2026-12-08)

## [0.37.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.1...guest-contracts-v0.37.2) (2026-12-07)

## [0.37.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.37.0...guest-contracts-v0.37.1) (2026-12-07)


### Refactoring

* **guest-contracts:** share the guest memory snapshot type ([#54813](https://github.com/okou-ai/okou/issues/54813)) ([234eb46](https://github.com/okou-ai/okou/commit/234eb46a4827629134527dc228de619c385aa56c)) [#54805](https://github.com/okou-ai/okou/issues/54805)

## [0.37.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.36.5...guest-contracts-v0.37.0) (2026-12-07)


### Features

* **guest-agent:** stream codex and claude code text deltas ([#54749](https://github.com/okou-ai/okou/issues/54749)) ([ea8a74b](https://github.com/okou-ai/okou/commit/ea8a74bb72fda1d115a6c8fbc5169cdb844973f0))


### Bug Fixes

* **pi:** classify mid-stream connection drops as response_connection_lost ([#54782](https://github.com/okou-ai/okou/issues/54782)) ([7d6d8c7](https://github.com/okou-ai/okou/commit/7d6d8c79aeb9bb3df2580758443c1ad475f6f3ae)) [#54753](https://github.com/okou-ai/okou/issues/54753)

## [0.36.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.36.4...guest-contracts-v0.36.5) (2026-12-07)


### Refactoring

* **guest-agent:** remove output secret masking ([#54764](https://github.com/okou-ai/okou/issues/54764)) ([7eccc37](https://github.com/okou-ai/okou/commit/7eccc37b728d027930aec326f0dd4559576ad772))

## [0.36.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.36.3...guest-contracts-v0.36.4) (2026-12-07)


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))

## [0.36.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.36.2...guest-contracts-v0.36.3) (2026-12-06)


### Refactoring

* **guest-contracts:** share required cgroup controller validation ([#54683](https://github.com/okou-ai/okou/issues/54683)) ([5753f4e](https://github.com/okou-ai/okou/commit/5753f4e4a499b9006f82d0660cb010889ce7c61e)) [#54682](https://github.com/okou-ai/okou/issues/54682)

## [0.36.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.36.1...guest-contracts-v0.36.2) (2026-12-06)

## [0.36.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.36.0...guest-contracts-v0.36.1) (2026-12-06)


### Bug Fixes

* **guest-tool-exec:** isolate antigravity run_command processes into per-tool cgroups ([#54510](https://github.com/okou-ai/okou/issues/54510)) ([189ec49](https://github.com/okou-ai/okou/commit/189ec496d08611104e14052874948906cbe11369))


### Performance Improvements

* **runner:** inline warm storage archives across home, sandbox, and multi-batch starts ([#54430](https://github.com/okou-ai/okou/issues/54430)) ([0f35bc4](https://github.com/okou-ai/okou/commit/0f35bc4932c3230ced2e39e95b22445e8a16bb93))

## [0.36.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.12...guest-contracts-v0.36.0) (2026-12-05)


### Features

* **antigravity:** surface personal memory under dedicated mount ([#54335](https://github.com/okou-ai/okou/issues/54335)) ([c5af491](https://github.com/okou-ai/okou/commit/c5af4911be7c45410afe064f6d1a85696fb9d6c3))

## [0.35.12](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.11...guest-contracts-v0.35.12) (2026-12-04)


### Bug Fixes

* **runner:** discover antigravity skill bundles ([#54243](https://github.com/okou-ai/okou/issues/54243)) ([acd1a44](https://github.com/okou-ai/okou/commit/acd1a449520b21476c93d8dc7d994aaa314806ab))

## [0.35.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.10...guest-contracts-v0.35.11) (2026-12-04)


### Performance Improvements

* **runner:** avoid staging archives in a single mixed storage apply ([#53404](https://github.com/okou-ai/okou/issues/53404)) ([db9eb7c](https://github.com/okou-ai/okou/commit/db9eb7c45276aa6a98d777d8fc2bbb95bbc1f18a))

## [0.35.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.9...guest-contracts-v0.35.10) (2026-12-03)

## [0.35.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.8...guest-contracts-v0.35.9) (2026-12-03)

## [0.35.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.7...guest-contracts-v0.35.8) (2026-12-03)

## [0.35.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.6...guest-contracts-v0.35.7) (2026-12-03)


### Refactoring

* **runner:** require the run debug flag ([#53110](https://github.com/okou-ai/okou/issues/53110)) ([83be711](https://github.com/okou-ai/okou/commit/83be7110f987d34967677c3afefb0a1d3c6e0048))

## [0.35.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.5...guest-contracts-v0.35.6) (2026-12-02)


### Refactoring

* **guest-agent:** retire the standalone session history verifier ([#53025](https://github.com/okou-ai/okou/issues/53025)) ([9826210](https://github.com/okou-ai/okou/commit/98262108953f185b22e48c56df1302c0b91ac286))
* **guest-contracts:** retire the claude zero-turn no-history failure class ([#53018](https://github.com/okou-ai/okou/issues/53018)) ([13f57b9](https://github.com/okou-ai/okou/commit/13f57b9ee5dc882c428bf0f4bc204069495e0e1b))

## [0.35.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.4...guest-contracts-v0.35.5) (2026-12-02)


### Performance Improvements

* **storage:** apply ready batches in one guest call ([#52861](https://github.com/okou-ai/okou/issues/52861)) ([dee7d29](https://github.com/okou-ai/okou/commit/dee7d2932971c355ad59354e21d83f15ff60a197))

## [0.35.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.3...guest-contracts-v0.35.4) (2026-12-02)


### Bug Fixes

* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))

## [0.35.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.2...guest-contracts-v0.35.3) (2026-12-02)

## [0.35.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.1...guest-contracts-v0.35.2) (2026-12-02)


### Refactoring

* **rust:** retire obsolete event-delivery carry counters ([#52536](https://github.com/okou-ai/okou/issues/52536)) ([dd495c5](https://github.com/okou-ai/okou/commit/dd495c5f37c780e02288a2713ac7b71eaa97d3f4))

## [0.35.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.35.0...guest-contracts-v0.35.1) (2026-12-01)


### Bug Fixes

* **runner:** decouple typing heartbeats and preserve activity summaries ([#52506](https://github.com/okou-ai/okou/issues/52506)) ([fda0d49](https://github.com/okou-ai/okou/commit/fda0d49f946ce20a39a2f02a092794abd9cebb75))

## [0.35.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.8...guest-contracts-v0.35.0) (2026-12-01)


### Features

* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))

## [0.34.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.7...guest-contracts-v0.34.8) (2026-12-01)

## [0.34.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.6...guest-contracts-v0.34.7) (2026-12-01)


### Refactoring

* **storage:** remove legacy home instruction cleanup ([#52322](https://github.com/okou-ai/okou/issues/52322)) ([5080f8f](https://github.com/okou-ai/okou/commit/5080f8f56817954b81d3bad3a5615c3dae186b88))

## [0.34.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.5...guest-contracts-v0.34.6) (2026-12-01)


### Performance Improvements

* **runner:** fold exact sandbox instructions check into guest restore ([#52309](https://github.com/okou-ai/okou/issues/52309)) ([db6f9fd](https://github.com/okou-ai/okou/commit/db6f9fd4da2aa1e37326474eaaa25436ddd14dc0))

## [0.34.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.4...guest-contracts-v0.34.5) (2026-12-01)


### Refactoring

* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))

## [0.34.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.3...guest-contracts-v0.34.4) (2026-12-01)


### Performance Improvements

* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))

## [0.34.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.2...guest-contracts-v0.34.3) (2026-11-30)

## [0.34.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.1...guest-contracts-v0.34.2) (2026-11-28)


### Performance Improvements

* **runner:** fold home instructions check into guest restore ([#51724](https://github.com/okou-ai/okou/issues/51724)) ([78de785](https://github.com/okou-ai/okou/commit/78de785bbbbf9acb8768a1d5d275a5f1bfd304f2))

## [0.34.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.34.0...guest-contracts-v0.34.1) (2026-11-28)

## [0.34.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.13...guest-contracts-v0.34.0) (2026-11-28)


### Features

* **antigravity:** enable native acp session resume and native audio voice prompts ([#51626](https://github.com/okou-ai/okou/issues/51626)) ([2d8e12a](https://github.com/okou-ai/okou/commit/2d8e12a11218b0de9be7f18d2b8ed97aa5fcb483))

## [0.33.13](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.12...guest-contracts-v0.33.13) (2026-11-27)


### Refactoring

* **runner:** retire preserved download checks for instructions ([#51570](https://github.com/okou-ai/okou/issues/51570)) ([8e032d2](https://github.com/okou-ai/okou/commit/8e032d2f6c483b9e12eab92fa68004b42af9f9e3))


### Performance Improvements

* **runner-storage:** inline warm archives during mixed storage apply ([#51600](https://github.com/okou-ai/okou/issues/51600)) ([bdb05ea](https://github.com/okou-ai/okou/commit/bdb05eaedd853330ed18649d06ea545e53700cba))

## [0.33.12](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.11...guest-contracts-v0.33.12) (2026-11-27)

## [0.33.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.10...guest-contracts-v0.33.11) (2026-11-27)


### Performance Improvements

* **runner:** reuse memory during the instructions check ([#51513](https://github.com/okou-ai/okou/issues/51513)) ([63edb54](https://github.com/okou-ai/okou/commit/63edb54e292ddc275688ac78ee7fb5158e563fa1))

## [0.33.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.9...guest-contracts-v0.33.10) (2026-11-27)

## [0.33.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.8...guest-contracts-v0.33.9) (2026-11-27)

## [0.33.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.7...guest-contracts-v0.33.8) (2026-11-27)


### Bug Fixes

* **runner:** continue on reused home storage path conflicts ([#51209](https://github.com/okou-ai/okou/issues/51209)) ([3b5b850](https://github.com/okou-ai/okou/commit/3b5b850feefe88f6001e7ea90a8dcf48e20d568e))

## [0.33.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.6...guest-contracts-v0.33.7) (2026-11-26)

## [0.33.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.5...guest-contracts-v0.33.6) (2026-11-26)

## [0.33.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.4...guest-contracts-v0.33.5) (2026-11-26)


### Bug Fixes

* **runner:** deliver member instructions to antigravity runs ([#51071](https://github.com/okou-ai/okou/issues/51071)) ([a62e7e4](https://github.com/okou-ai/okou/commit/a62e7e45026cea7ea7dc4fca79146226360961ee))

## [0.33.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.3...guest-contracts-v0.33.4) (2026-11-26)

## [0.33.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.2...guest-contracts-v0.33.3) (2026-11-25)

## [0.33.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.1...guest-contracts-v0.33.2) (2026-11-24)


### Performance Improvements

* **runner:** compact decoded storage apply manifests ([#50508](https://github.com/okou-ai/okou/issues/50508)) ([65487f7](https://github.com/okou-ai/okou/commit/65487f765b77fdb941a715f238660dc3add05f81))

## [0.33.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.33.0...guest-contracts-v0.33.1) (2026-11-24)

## [0.33.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.33...guest-contracts-v0.33.0) (2026-11-24)


### Features

* **runner:** execute gemini 4 turns with antigravity cli ([#50389](https://github.com/okou-ai/okou/issues/50389)) ([17f9b83](https://github.com/okou-ai/okou/commit/17f9b831b49c876e71002ac641b338badf0bff40))

## [0.32.33](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.32...guest-contracts-v0.32.33) (2026-11-23)


### Performance Improvements

* **runner:** prewarm committed memory archives ([#50072](https://github.com/okou-ai/okou/issues/50072)) ([9c7ce5a](https://github.com/okou-ai/okou/commit/9c7ce5ab35704edc606231b1976ab826fa8e4df3))

## [0.32.32](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.31...guest-contracts-v0.32.32) (2026-11-22)

## [0.32.31](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.30...guest-contracts-v0.32.31) (2026-11-22)

## [0.32.30](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.29...guest-contracts-v0.32.30) (2026-11-20)


### Refactoring

* **runner:** retire optional execution package handling ([#49568](https://github.com/okou-ai/okou/issues/49568)) ([3ec3a12](https://github.com/okou-ai/okou/commit/3ec3a12f234394a2594d07852747fe45f1c08433))

## [0.32.29](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.28...guest-contracts-v0.32.29) (2026-11-20)


### Bug Fixes

* **runner:** isolate optional package mount failures ([#49375](https://github.com/okou-ai/okou/issues/49375)) ([56468e0](https://github.com/okou-ai/okou/commit/56468e04dfb10c1adce08e41698106db41ec6bf3))

## [0.32.28](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.27...guest-contracts-v0.32.28) (2026-11-20)


### Performance Improvements

* **guest-storage:** pass large decoded inputs in sealed descriptors ([#49206](https://github.com/okou-ai/okou/issues/49206)) ([b48b19f](https://github.com/okou-ai/okou/commit/b48b19f606fe851dc9faa04995c2d1fdaef7203a))

## [0.32.27](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.26...guest-contracts-v0.32.27) (2026-11-19)


### Refactoring

* **rust:** share vectored log writes ([#49127](https://github.com/okou-ai/okou/issues/49127)) ([4592830](https://github.com/okou-ai/okou/commit/45928304aad5dc912cf2aafe9c6b241c03f1c063))

## [0.32.26](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.25...guest-contracts-v0.32.26) (2026-11-19)


### Performance Improvements

* **guest-control:** stream large file writes into sealed inputs ([#49029](https://github.com/okou-ai/okou/issues/49029)) ([4c926a5](https://github.com/okou-ai/okou/commit/4c926a5a96d2fd68883a5be1b34247f62389f2d2))

## [0.32.25](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.24...guest-contracts-v0.32.25) (2026-11-19)


### Refactoring

* **guest-contracts:** borrow the private replacement directory for sync ([#48806](https://github.com/okou-ai/okou/issues/48806)) ([0e60429](https://github.com/okou-ai/okou/commit/0e60429c5387b4ec532ef1e9a30db23c563e0c9c))

## [0.32.24](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.23...guest-contracts-v0.32.24) (2026-11-18)


### Refactoring

* **rust:** use typed directory entry operations ([#48730](https://github.com/okou-ai/okou/issues/48730)) ([5856c31](https://github.com/okou-ai/okou/commit/5856c31954cc37ce63770f5747a02b3da7c8676d))

## [0.32.23](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.22...guest-contracts-v0.32.23) (2026-11-18)


### Performance Improvements

* **api:** remove execution-startup secret encryption ([#48677](https://github.com/okou-ai/okou/issues/48677)) ([ffad11e](https://github.com/okou-ai/okou/commit/ffad11eaaca4de2da2218225794d16f39c2b7796))

## [0.32.22](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.21...guest-contracts-v0.32.22) (2026-11-18)

## [0.32.21](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.20...guest-contracts-v0.32.21) (2026-11-18)


### Bug Fixes

* classify codex terminal failures and agent oom ([#48521](https://github.com/okou-ai/okou/issues/48521)) ([00075f2](https://github.com/okou-ai/okou/commit/00075f2f8a0d64e6aa8c3cecc8dc7bdc6cccde5f))
* **runner:** bound guest disk recovery by time and capacity ([#48523](https://github.com/okou-ai/okou/issues/48523)) ([6107729](https://github.com/okou-ai/okou/commit/61077298e7c6594e68b818d99c5ec5eeab68ae6b))

## [0.32.20](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.19...guest-contracts-v0.32.20) (2026-11-18)


### Performance Improvements

* **runner:** borrow decoded file contents during guest apply ([#48426](https://github.com/okou-ai/okou/issues/48426)) ([cb7d9e7](https://github.com/okou-ai/okou/commit/cb7d9e73ee9bf10be6ce4466526c8c39414011cb))

## [0.32.19](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.18...guest-contracts-v0.32.19) (2026-11-18)


### Refactoring

* delegate file opens to owned descriptor apis ([#48437](https://github.com/okou-ai/okou/issues/48437)) ([5ef5cab](https://github.com/okou-ai/okou/commit/5ef5cab9bc706528c66d21a9315fd76ed8e1ea10))

## [0.32.18](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.17...guest-contracts-v0.32.18) (2026-11-17)

## [0.32.17](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.16...guest-contracts-v0.32.17) (2026-11-17)


### Bug Fixes

* **guest-agent:** classify disk exhaustion before completion ([#48222](https://github.com/okou-ai/okou/issues/48222)) ([2ba7427](https://github.com/okou-ai/okou/commit/2ba742774dce0ce2d76c4a2064fb78e75af0dcf3))

## [0.32.16](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.15...guest-contracts-v0.32.16) (2026-11-17)


### Refactoring

* **runner:** remove unused execution overrides ([#48162](https://github.com/okou-ai/okou/issues/48162)) ([1f0afc6](https://github.com/okou-ai/okou/commit/1f0afc6aa21f773b54c1d64b540280698e58f699))

## [0.32.15](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.14...guest-contracts-v0.32.15) (2026-11-17)


### Refactoring

* use typed resource usage sampling ([#48150](https://github.com/okou-ai/okou/issues/48150)) ([5eef290](https://github.com/okou-ai/okou/commit/5eef290885295b75469ba5966dfd01a1f1e55af5))

## [0.32.14](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.13...guest-contracts-v0.32.14) (2026-11-17)

## [0.32.13](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.12...guest-contracts-v0.32.13) (2026-11-16)

## [0.32.12](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.11...guest-contracts-v0.32.12) (2026-11-16)


### Refactoring

* **runtime:** share sorted environment entry validation ([#47883](https://github.com/okou-ai/okou/issues/47883)) ([2170f64](https://github.com/okou-ai/okou/commit/2170f647745a06ae5957e4e230ff3701a9b14e1f))

## [0.32.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.10...guest-contracts-v0.32.11) (2026-11-16)

## [0.32.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.9...guest-contracts-v0.32.10) (2026-11-16)

## [0.32.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.8...guest-contracts-v0.32.9) (2026-11-15)

## [0.32.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.7...guest-contracts-v0.32.8) (2026-11-14)

## [0.32.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.6...guest-contracts-v0.32.7) (2026-11-14)


### Refactoring

* **rust:** type internal owned descriptor permission changes ([#47128](https://github.com/okou-ai/okou/issues/47128)) ([991e0d8](https://github.com/okou-ai/okou/commit/991e0d807829bc2e51169b17e18f9d618cc105a9))
* **rust:** type internal owned descriptor stat checks ([#47124](https://github.com/okou-ai/okou/issues/47124)) ([5e36773](https://github.com/okou-ai/okou/commit/5e36773632938b2b6ba02fecd4768941a7ce3fd4))

## [0.32.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.5...guest-contracts-v0.32.6) (2026-11-13)

## [0.32.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.4...guest-contracts-v0.32.5) (2026-11-12)


### Refactoring

* **guest-contracts:** centralize final history identity validation ([#46825](https://github.com/okou-ai/okou/issues/46825)) ([7efa2a0](https://github.com/okou-ai/okou/commit/7efa2a080a57b022099099497ff83a38b9c68bed))

## [0.32.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.3...guest-contracts-v0.32.4) (2026-11-11)

## [0.32.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.2...guest-contracts-v0.32.3) (2026-11-11)


### Refactoring

* **rust:** centralize trusted guest runtime environment defaults ([#46574](https://github.com/okou-ai/okou/issues/46574)) ([1825ca0](https://github.com/okou-ai/okou/commit/1825ca0a55e905352bf50207d4abfac426d1e108))

## [0.32.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.1...guest-contracts-v0.32.2) (2026-11-11)


### Refactoring

* **test-support:** own restrictive directory permissions ([#46500](https://github.com/okou-ai/okou/issues/46500)) ([4a5cbda](https://github.com/okou-ai/okou/commit/4a5cbdab942908086d3190f678556b93d55f8eb1))

## [0.32.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.32.0...guest-contracts-v0.32.1) (2026-11-09)


### Documentation

* **rust:** correct reuse home-mount failure ordering ([#46089](https://github.com/okou-ai/okou/issues/46089)) ([465e509](https://github.com/okou-ai/okou/commit/465e509c2ad37d1183d22baf02f3483857a7ce45))

## [0.32.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.31.1...guest-contracts-v0.32.0) (2026-11-08)


### Features

* prepare template guidance bundle readers ([#45935](https://github.com/okou-ai/okou/issues/45935)) ([f7dce82](https://github.com/okou-ai/okou/commit/f7dce82c3f8feef4c1b1269552c69b839cfcf9c6))

## [0.31.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.31.0...guest-contracts-v0.31.1) (2026-11-07)


### Performance Improvements

* **runner:** overlap ready storage with cold archive delivery ([#45841](https://github.com/okou-ai/okou/issues/45841)) ([109d67a](https://github.com/okou-ai/okou/commit/109d67a03b63a3e53938af322ae13a7dd6507a52))

## [0.31.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.30.4...guest-contracts-v0.31.0) (2026-11-07)


### Features

* **guest-storage:** add event-driven pending archive readiness ([#45766](https://github.com/okou-ai/okou/issues/45766)) ([2fe135a](https://github.com/okou-ai/okou/commit/2fe135ae51a7a4a3624917b3a987b43ab142b9b5))

## [0.30.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.30.3...guest-contracts-v0.30.4) (2026-11-06)


### Refactoring

* **rust:** centralize the guest timezone name contract ([#45757](https://github.com/okou-ai/okou/issues/45757)) ([42118c3](https://github.com/okou-ai/okou/commit/42118c395c62650600d4eb3e41e841876510eb75))

## [0.30.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.30.2...guest-contracts-v0.30.3) (2026-11-04)


### Refactoring

* **storage:** share canonical mount-path uniqueness validation ([#45042](https://github.com/okou-ai/okou/issues/45042)) ([893d967](https://github.com/okou-ai/okou/commit/893d967b6c850f220a45e8f011822a1fdf0340a1))


### Performance Improvements

* **runner:** bypass shell setup for fixed instruction preparation ([#45031](https://github.com/okou-ai/okou/issues/45031)) ([57a4b14](https://github.com/okou-ai/okou/commit/57a4b1496559234cd35b93565e135727c00202a9))

## [0.30.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.30.1...guest-contracts-v0.30.2) (2026-11-03)


### Refactoring

* **guest-control:** retire orphaned identity verifier role ([#44960](https://github.com/okou-ai/okou/issues/44960)) ([46476ac](https://github.com/okou-ai/okou/commit/46476ac6245a6e94ea2ba7d1cc8ed2b4d3bf45e1))

## [0.30.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.30.0...guest-contracts-v0.30.1) (2026-11-03)


### Bug Fixes

* attribute local firewall auth failures through run completion ([#44847](https://github.com/okou-ai/okou/issues/44847)) ([d672c61](https://github.com/okou-ai/okou/commit/d672c6141ad26b6f19522363841b7659a7c38673))

## [0.30.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.6...guest-contracts-v0.30.0) (2026-11-03)


### Features

* **runner:** support connector account binding replacement ([#44759](https://github.com/okou-ai/okou/issues/44759)) ([559aa9f](https://github.com/okou-ai/okou/commit/559aa9f92e275444ae31a317a656e95bc2db2910))


### Refactoring

* **runner:** reuse applied instructions and normalize claim storage ([#44702](https://github.com/okou-ai/okou/issues/44702)) ([0265020](https://github.com/okou-ai/okou/commit/0265020ba6235f07e0a03027826c336cceeee4eb))

## [0.29.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.5...guest-contracts-v0.29.6) (2026-11-02)


### Refactoring

* **runner:** unify content bundle caching through storage planning ([#44595](https://github.com/okou-ai/okou/issues/44595)) ([71bb2b9](https://github.com/okou-ai/okou/commit/71bb2b9ff1b61f769497d6af79af182dbf510209))

## [0.29.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.4...guest-contracts-v0.29.5) (2026-11-02)


### Refactoring

* **rust:** share guest cgroup populated-state parsing ([#44583](https://github.com/okou-ai/okou/issues/44583)) ([f06f9c1](https://github.com/okou-ai/okou/commit/f06f9c1ddc0986c80cfdf807f30b81d076e28cc7))

## [0.29.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.3...guest-contracts-v0.29.4) (2026-11-01)


### Refactoring

* **rust:** consolidate remaining test modules ([#44510](https://github.com/okou-ai/okou/issues/44510)) ([118202f](https://github.com/okou-ai/okou/commit/118202f39eea0d0872205d09a1ef19f90882fad9))

## [0.29.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.2...guest-contracts-v0.29.3) (2026-10-31)


### Refactoring

* **runner:** retire legacy content delivery ([#44383](https://github.com/okou-ai/okou/issues/44383)) ([aa52387](https://github.com/okou-ai/okou/commit/aa52387e9a4e19abdae3d5ab7a7be54f6b10fafd))

## [0.29.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.1...guest-contracts-v0.29.2) (2026-10-30)


### Bug Fixes

* reuse storage archive delivery for content bundles ([#44340](https://github.com/okou-ai/okou/issues/44340)) ([24073bf](https://github.com/okou-ai/okou/commit/24073bf2f0df9edce9625b89fa0a06af356e92ec))

## [0.29.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.29.0...guest-contracts-v0.29.1) (2026-10-30)


### Refactoring

* **rust:** retire orphaned codex session cleanup ([#44237](https://github.com/okou-ai/okou/issues/44237)) ([f46f3e6](https://github.com/okou-ai/okou/commit/f46f3e6f4c1c880a79b75eb1ef295913133c0956))

## [0.29.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.28.5...guest-contracts-v0.29.0) (2026-10-30)


### Features

* prepare content-addressed instruction and workflow bundles ([#44189](https://github.com/okou-ai/okou/issues/44189)) ([fc8f994](https://github.com/okou-ai/okou/commit/fc8f99468cc7946843620ff655ae22c09f9cb2ae))

## [0.28.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.28.4...guest-contracts-v0.28.5) (2026-10-30)


### Bug Fixes

* log claude account verification failures at info ([#44165](https://github.com/okou-ai/okou/issues/44165)) ([6c13dec](https://github.com/okou-ai/okou/commit/6c13dec6a6f7d0ed8981656fc309c0a4e44a254d))
* **runner:** clean terminal homes without initialized runtime directories ([#44163](https://github.com/okou-ai/okou/issues/44163)) ([486040f](https://github.com/okou-ai/okou/commit/486040fb0979e385ecc3b165206cbebf996f3e28))

## [0.28.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.28.3...guest-contracts-v0.28.4) (2026-10-29)

## [0.28.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.28.2...guest-contracts-v0.28.3) (2026-10-29)

## [0.28.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.28.1...guest-contracts-v0.28.2) (2026-10-28)


### Bug Fixes

* **pi:** classify opaque codex bad requests ([#43630](https://github.com/okou-ai/okou/issues/43630)) ([fd956ef](https://github.com/okou-ai/okou/commit/fd956ef072e4118fdc15a39febed4e286f479b5d))

## [0.28.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.28.0...guest-contracts-v0.28.1) (2026-10-27)


### Performance Improvements

* **runner:** batch workflow document publication and application ([#43510](https://github.com/okou-ai/okou/issues/43510)) ([74cce31](https://github.com/okou-ai/okou/commit/74cce31a39c11dbfd04c263d7386216e99485011))

## [0.28.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.8...guest-contracts-v0.28.0) (2026-10-27)


### Features

* distribute custom workflows at claim time ([#43216](https://github.com/okou-ai/okou/issues/43216)) ([99d4e93](https://github.com/okou-ai/okou/commit/99d4e9344183b0268dae810d555c39f8573eccb1))

## [0.27.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.7...guest-contracts-v0.27.8) (2026-10-27)


### Bug Fixes

* classify all-endpoint model guardrail refusals ([#43337](https://github.com/okou-ai/okou/issues/43337)) ([c2a90f0](https://github.com/okou-ai/okou/commit/c2a90f0c2bf594775579b7b00c27e3cad6d87a19))

## [0.27.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.6...guest-contracts-v0.27.7) (2026-10-26)


### Performance Improvements

* **runner-executor:** encode validated storage payloads per batch ([#43099](https://github.com/okou-ai/okou/issues/43099)) ([6b8bf73](https://github.com/okou-ai/okou/commit/6b8bf73c0148dead786b8ecd48caefa5e2c9947e))

## [0.27.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.5...guest-contracts-v0.27.6) (2026-10-26)


### Refactoring

* **guest-contracts:** retire obsolete event-upload failure class ([#43010](https://github.com/okou-ai/okou/issues/43010)) ([9baa346](https://github.com/okou-ai/okou/commit/9baa346113c4e0b241ae71579b3019f5361c9364))


### Performance Improvements

* **runner:** batch instruction sources with bootstrap files ([#43021](https://github.com/okou-ai/okou/issues/43021)) ([929b0c4](https://github.com/okou-ai/okou/commit/929b0c4ebb8730bb795478d218202c3424e82879))

## [0.27.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.4...guest-contracts-v0.27.5) (2026-10-25)


### Performance Improvements

* **runner:** borrow canonical storage manifest entries ([#42894](https://github.com/okou-ai/okou/issues/42894)) ([ee39444](https://github.com/okou-ai/okou/commit/ee39444f77ba7901fbc7e2a5319da9a168189f5e))

## [0.27.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.3...guest-contracts-v0.27.4) (2026-10-25)


### Performance Improvements

* **runner:** index decoded mount ownership checks ([#42773](https://github.com/okou-ai/okou/issues/42773)) ([41e0886](https://github.com/okou-ai/okou/commit/41e088645e693f25d23daad3ad2ca4627e6ae4b1))

## [0.27.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.2...guest-contracts-v0.27.3) (2026-10-25)


### Performance Improvements

* **storage:** avoid repeated decoded file path parsing ([#42778](https://github.com/okou-ai/okou/issues/42778)) ([d110db6](https://github.com/okou-ai/okou/commit/d110db669b585905b4a1a0eb811944c78ef16d4b))

## [0.27.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.1...guest-contracts-v0.27.2) (2026-10-23)

## [0.27.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.27.0...guest-contracts-v0.27.1) (2026-10-23)


### Bug Fixes

* **guest-agent:** make event delivery best effort ([#42518](https://github.com/okou-ai/okou/issues/42518)) ([fd4ea82](https://github.com/okou-ai/okou/commit/fd4ea829931a39280cd8af7865af87f9aacca8c1))

## [0.27.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.11...guest-contracts-v0.27.0) (2026-10-23)


### Features

* **storage:** prepare wider decoded memory readers ([#42504](https://github.com/okou-ai/okou/issues/42504)) ([9fbbccc](https://github.com/okou-ai/okou/commit/9fbbccc221bd19847e65b6e5622ba639fba596fc))

## [0.26.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.10...guest-contracts-v0.26.11) (2026-10-23)

## [0.26.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.9...guest-contracts-v0.26.10) (2026-10-22)


### Bug Fixes

* **runner:** recover disk-full startup through blank and cold ([#42289](https://github.com/okou-ai/okou/issues/42289)) ([b7a350a](https://github.com/okou-ai/okou/commit/b7a350adb56582cb54d7dfcbc22ec34a224bd162))

## [0.26.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.8...guest-contracts-v0.26.9) (2026-10-22)


### Bug Fixes

* **runner:** reclaim disposable caches after bootstrap disk exhaustion ([#42225](https://github.com/okou-ai/okou/issues/42225)) ([cbe68e7](https://github.com/okou-ai/okou/commit/cbe68e780c1565d43e2fa32491e1350d47355229))

## [0.26.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.7...guest-contracts-v0.26.8) (2026-10-21)

## [0.26.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.6...guest-contracts-v0.26.7) (2026-10-21)


### Bug Fixes

* **runner:** report event delivery response observations ([#41984](https://github.com/okou-ai/okou/issues/41984)) ([475bb68](https://github.com/okou-ai/okou/commit/475bb6814312a44d248c696149dfae0364418dd7))

## [0.26.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.5...guest-contracts-v0.26.6) (2026-10-20)


### Refactoring

* retire agent instruction storage ([#41860](https://github.com/okou-ai/okou/issues/41860)) ([b4a90a6](https://github.com/okou-ai/okou/commit/b4a90a6b3f79527f91836df6a2bcc8fe81c622e8))

## [0.26.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.4...guest-contracts-v0.26.5) (2026-10-20)


### Refactoring

* retire sandbox file debugging stack ([#41808](https://github.com/okou-ai/okou/issues/41808)) ([430cb92](https://github.com/okou-ai/okou/commit/430cb92b5431e1554d0a1dceed6d9cfb27762921))

## [0.26.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.3...guest-contracts-v0.26.4) (2026-10-20)


### Bug Fixes

* log provider image-size rejections as expected input failures ([#41635](https://github.com/okou-ai/okou/issues/41635)) ([d0bce92](https://github.com/okou-ai/okou/commit/d0bce92f6c403596f5f2210fe24051f452d53ecb))
* **runner:** align codex stdio framing with upstream ([#41530](https://github.com/okou-ai/okou/issues/41530)) ([a514057](https://github.com/okou-ai/okou/commit/a5140578b5b1829b4bbcfebf583486299c8fdeb9))
* **runner:** attribute nested codex child oom kills ([#41641](https://github.com/okou-ai/okou/issues/41641)) ([ff587f5](https://github.com/okou-ai/okou/commit/ff587f591fbf75370f90ab510b7e1dea03a16df0))
* **runner:** retain native codex failure evidence ([#41632](https://github.com/okou-ai/okou/issues/41632)) ([4688a72](https://github.com/okou-ai/okou/commit/4688a72a87552541b43c80769a926907f5e74921))

## [0.26.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.2...guest-contracts-v0.26.3) (2026-10-19)

## [0.26.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.1...guest-contracts-v0.26.2) (2026-10-19)


### Bug Fixes

* **runner:** align telemetry shutdown and predecessor wait budgets ([#41263](https://github.com/okou-ai/okou/issues/41263)) ([3143521](https://github.com/okou-ai/okou/commit/3143521e47e215d52050a3c6092b68e32f450e3a))

## [0.26.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.26.0...guest-contracts-v0.26.1) (2026-10-19)

## [0.26.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.25.5...guest-contracts-v0.26.0) (2026-10-17)


### Features

* **sandbox:** add bounded file reads to fs v3 ([#40931](https://github.com/okou-ai/okou/issues/40931)) ([cc0d352](https://github.com/okou-ai/okou/commit/cc0d352860e96b1f45746e30bb17112b293003e2))

## [0.25.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.25.4...guest-contracts-v0.25.5) (2026-10-16)


### Refactoring

* **rust:** retire orphaned history archive selectors ([#40652](https://github.com/okou-ai/okou/issues/40652)) ([12e6555](https://github.com/okou-ai/okou/commit/12e6555d00072f49d7d96e6cddb6f8ca4d079082))

## [0.25.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.25.3...guest-contracts-v0.25.4) (2026-10-16)

## [0.25.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.25.2...guest-contracts-v0.25.3) (2026-10-15)

## [0.25.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.25.1...guest-contracts-v0.25.2) (2026-10-15)


### Refactoring

* **pi:** always use the runner-bundled cli ([#40232](https://github.com/okou-ai/okou/issues/40232)) ([dfff160](https://github.com/okou-ai/okou/commit/dfff1605013103371cd90962ee5b54c80fc93140))

## [0.25.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.25.0...guest-contracts-v0.25.1) (2026-10-15)

## [0.25.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.24.0...guest-contracts-v0.25.0) (2026-10-15)


### Features

* add a live sandbox files sidebar with directory navigation ([#40112](https://github.com/okou-ai/okou/issues/40112)) ([b1a320c](https://github.com/okou-ai/okou/commit/b1a320ca71c1ddafd5e867157db868dc31d88fce))

## [0.24.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.23.3...guest-contracts-v0.24.0) (2026-10-15)


### Features

* continue threads through retained native sandbox history ([#40048](https://github.com/okou-ai/okou/issues/40048)) ([2b6ff73](https://github.com/okou-ai/okou/commit/2b6ff735fcfb0d4f5baf5fd131bcc10ae8a325d3))


### Bug Fixes

* **runner:** align task oom priority and correct runtime attribution ([#40068](https://github.com/okou-ai/okou/issues/40068)) ([b94851a](https://github.com/okou-ai/okou/commit/b94851a584b74d0edfbd53e46576cb66ff753c64))


### Refactoring

* retire legacy run reuse outcome metadata ([#40102](https://github.com/okou-ai/okou/issues/40102)) ([005af49](https://github.com/okou-ai/okou/commit/005af4965ced3ca60293140d6ede62ec5acaeaeb))

## [0.23.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.23.2...guest-contracts-v0.23.3) (2026-10-14)

## [0.23.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.23.1...guest-contracts-v0.23.2) (2026-10-14)

## [0.23.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.23.0...guest-contracts-v0.23.1) (2026-10-14)


### Bug Fixes

* **runner:** distinguish blank and cold sandbox startup ([#39847](https://github.com/okou-ai/okou/issues/39847)) ([03a34c1](https://github.com/okou-ai/okou/commit/03a34c1f15dc5f0d807658b7687ad300bbfe90ec))

## [0.23.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.22.3...guest-contracts-v0.23.0) (2026-10-14)


### Features

* add shared sandbox channel protocol and peer ([#39789](https://github.com/okou-ai/okou/issues/39789)) ([e50944d](https://github.com/okou-ai/okou/commit/e50944da2ecbf4eb66b6518f4cbad7598fd72833))

## [0.22.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.22.2...guest-contracts-v0.22.3) (2026-10-13)


### Performance Improvements

* **runner:** attribute guest storage dispatch and response preparation ([#39756](https://github.com/okou-ai/okou/issues/39756)) ([416309e](https://github.com/okou-ai/okou/commit/416309e883204e493c82c389bd90014067627b7c))

## [0.22.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.22.1...guest-contracts-v0.22.2) (2026-10-13)


### Refactoring

* clarify history and memory publication terminology ([#39590](https://github.com/okou-ai/okou/issues/39590)) ([f823402](https://github.com/okou-ai/okou/commit/f8234029d7e29d76cc64ea09d8210c34e1c07f28))

## [0.22.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.22.0...guest-contracts-v0.22.1) (2026-10-12)

## [0.22.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.21.1...guest-contracts-v0.22.0) (2026-10-12)


### Features

* **pi:** manage background subagents in nested guest task domains ([#38611](https://github.com/okou-ai/okou/issues/38611)) ([72a5d7f](https://github.com/okou-ai/okou/commit/72a5d7f01c854f713efce0c095b50edde6ac889a))


### Refactoring

* **runner:** finish home cache cleanup ([#39301](https://github.com/okou-ai/okou/issues/39301)) ([40103fe](https://github.com/okou-ai/okou/commit/40103fe690a91412d3f01841a08dc306d52773f9))

## [0.21.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.21.0...guest-contracts-v0.21.1) (2026-10-12)


### Refactoring

* **runner:** retire workspace protocol and application sql ([#38837](https://github.com/okou-ai/okou/issues/38837)) ([a932f1f](https://github.com/okou-ai/okou/commit/a932f1f86ae10eb624fa3ff3bccc851ba4809a7e))

## [0.21.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.20.2...guest-contracts-v0.21.0) (2026-10-11)


### Features

* **guest:** manage task runtimes and image batch workers ([#38762](https://github.com/okou-ai/okou/issues/38762)) ([dbb7241](https://github.com/okou-ai/okou/commit/dbb72412af7116f4e27419057023d51bbf203613))


### Bug Fixes

* **rust:** remove the release graph cycle between contracts and ipc ([#39029](https://github.com/okou-ai/okou/issues/39029)) ([5441dd6](https://github.com/okou-ai/okou/commit/5441dd60e2c24925c05cb2f38df002c396920b25))


### Performance Improvements

* **runner-network:** decouple dns readiness constants from firecracker ([#38859](https://github.com/okou-ai/okou/issues/38859)) ([78ce425](https://github.com/okou-ai/okou/commit/78ce4259eb3679b088a55c507c9d4962c263df4c))

## [0.20.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.20.1...guest-contracts-v0.20.2) (2026-10-10)


### Refactoring

* name native history and pi memory publications explicitly ([#38679](https://github.com/okou-ai/okou/issues/38679)) ([e5b1d4e](https://github.com/okou-ai/okou/commit/e5b1d4ed7bd2f8b54e01352e762e1f9eec5c3a39))
* simplify pi memory results and finalization diagnostics ([#38765](https://github.com/okou-ai/okou/issues/38765)) ([cdd6a0a](https://github.com/okou-ai/okou/commit/cdd6a0abe3f5880e98a02da8df5143232d7632e1))

## [0.20.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.20.0...guest-contracts-v0.20.1) (2026-10-10)

## [0.20.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.19.2...guest-contracts-v0.20.0) (2026-10-10)


### Features

* **runner:** retain home images with verified history ([#38498](https://github.com/okou-ai/okou/issues/38498)) ([8b100e4](https://github.com/okou-ai/okou/commit/8b100e433e5933242c418dbfe1c1f3efd15a9b87))

## [0.19.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.19.1...guest-contracts-v0.19.2) (2026-10-10)

## [0.19.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.19.0...guest-contracts-v0.19.1) (2026-10-10)

## [0.19.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.11...guest-contracts-v0.19.0) (2026-10-09)


### Features

* **storage:** prepare large decoded storage readers (1/2) ([#38396](https://github.com/okou-ai/okou/issues/38396)) ([fe12503](https://github.com/okou-ai/okou/commit/fe12503564388499b06ba2b42f45b33fe641a032))

## [0.18.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.10...guest-contracts-v0.18.11) (2026-10-09)


### Bug Fixes

* **guest-agent:** describe terminal event delivery failures accurately ([#38356](https://github.com/okou-ai/okou/issues/38356)) ([9a32460](https://github.com/okou-ai/okou/commit/9a3246062f207542dcc8d7af66dad9f97210b498))

## [0.18.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.9...guest-contracts-v0.18.10) (2026-10-09)


### Bug Fixes

* **runner:** reconcile retained state and scrub terminal private files ([#38153](https://github.com/okou-ai/okou/issues/38153)) ([9824493](https://github.com/okou-ai/okou/commit/9824493f88b89ad219b243438d635e6cd085514b))

## [0.18.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.8...guest-contracts-v0.18.9) (2026-10-09)

## [0.18.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.7...guest-contracts-v0.18.8) (2026-10-08)


### Documentation

* **rust:** correct request-driven installed cli parity docs ([#38108](https://github.com/okou-ai/okou/issues/38108)) ([1555ef4](https://github.com/okou-ai/okou/commit/1555ef40d2a57d13db5032088c0585a6a93d02ec))

## [0.18.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.6...guest-contracts-v0.18.7) (2026-10-08)

## [0.18.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.5...guest-contracts-v0.18.6) (2026-10-07)

## [0.18.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.4...guest-contracts-v0.18.5) (2026-10-07)


### Refactoring

* remove remaining model provider residue ([#37870](https://github.com/okou-ai/okou/issues/37870)) ([a93133b](https://github.com/okou-ai/okou/commit/a93133b0493858a39924a1206ff5a5677e43cad6))

## [0.18.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.3...guest-contracts-v0.18.4) (2026-10-07)

## [0.18.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.2...guest-contracts-v0.18.3) (2026-10-02)

## [0.18.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.1...guest-contracts-v0.18.2) (2026-10-01)

## [0.18.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.18.0...guest-contracts-v0.18.1) (2026-09-30)

## [0.18.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.13...guest-contracts-v0.18.0) (2026-09-30)


### Features

* **runner:** add private run-scoped guest duplex channel ([#37113](https://github.com/okou-ai/okou/issues/37113)) ([5487cfc](https://github.com/okou-ai/okou/commit/5487cfce060b5072409b8a0d944a7d1528ffbd91))

## [0.17.13](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.12...guest-contracts-v0.17.13) (2026-09-30)

## [0.17.12](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.11...guest-contracts-v0.17.12) (2026-09-29)

## [0.17.11](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.10...guest-contracts-v0.17.11) (2026-09-29)

## [0.17.10](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.9...guest-contracts-v0.17.10) (2026-09-28)

## [0.17.9](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.8...guest-contracts-v0.17.9) (2026-09-28)


### Refactoring

* **runner:** chat queue release 6 - steer endpoints and sandbox-first pi ([#37175](https://github.com/okou-ai/okou/issues/37175)) ([2ccafb0](https://github.com/okou-ai/okou/commit/2ccafb0e9add22ecefebd62785e7ecafe05a8ea7))

## [0.17.8](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.7...guest-contracts-v0.17.8) (2026-09-28)

## [0.17.7](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.6...guest-contracts-v0.17.7) (2026-09-27)


### Performance Improvements

* **storage:** avoid copying decoded files payload on input encoding ([#37046](https://github.com/okou-ai/okou/issues/37046)) ([e7d3762](https://github.com/okou-ai/okou/commit/e7d3762b33c7b491a99d06715f012be08fc4d3e5))

## [0.17.6](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.5...guest-contracts-v0.17.6) (2026-09-26)

## [0.17.5](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.4...guest-contracts-v0.17.5) (2026-09-25)

## [0.17.4](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.3...guest-contracts-v0.17.4) (2026-09-25)

## [0.17.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.2...guest-contracts-v0.17.3) (2026-09-24)

## [0.17.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.1...guest-contracts-v0.17.2) (2026-09-23)


### Performance Improvements

* **runner:** avoid redundant storage payload copy ([#36413](https://github.com/okou-ai/okou/issues/36413)) ([cf8de50](https://github.com/okou-ai/okou/commit/cf8de509095c36bdd1f3ac86a2388b675488a228))

## [0.17.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.17.0...guest-contracts-v0.17.1) (2026-09-23)

## [0.17.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.16.1...guest-contracts-v0.17.0) (2026-09-22)


### Features

* **pi:** key installed-CLI parity on a session-construction digest ([#36142](https://github.com/okou-ai/okou/issues/36142)) ([322efb6](https://github.com/okou-ai/okou/commit/322efb6d72508e15b90dc788100a776da1485751)), closes [#35967](https://github.com/okou-ai/okou/issues/35967)

## [0.16.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.16.0...guest-contracts-v0.16.1) (2026-09-22)


### Bug Fixes

* **guest-contracts:** derive exec log severity from the agent-domain kill ([#36077](https://github.com/okou-ai/okou/issues/36077)) ([0360058](https://github.com/okou-ai/okou/commit/03600589df8d44b36e58b1aefb97235598840a6e)), closes [#36027](https://github.com/okou-ai/okou/issues/36027)

## [0.16.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.15.3...guest-contracts-v0.16.0) (2026-09-22)


### Features

* **runner:** install the versioned okou cli into the rootfs and gate its use by runtime version ([#36000](https://github.com/okou-ai/okou/issues/36000)) ([8d8f3a3](https://github.com/okou-ai/okou/commit/8d8f3a3e14d23f7471e0773bd9acb988f59217af))

## [0.15.3](https://github.com/okou-ai/okou/compare/guest-contracts-v0.15.2...guest-contracts-v0.15.3) (2026-09-21)


### Performance Improvements

* **pi:** measure pi sandbox startup at parity with codex ([#35896](https://github.com/okou-ai/okou/issues/35896)) ([72604f0](https://github.com/okou-ai/okou/commit/72604f0ca4ea5785ce9be83f57c76a9a493df38f))

## [0.15.2](https://github.com/okou-ai/okou/compare/guest-contracts-v0.15.1...guest-contracts-v0.15.2) (2026-09-21)


### Performance Improvements

* **runner:** overlap workspace history restore ([#35766](https://github.com/okou-ai/okou/issues/35766)) ([022ac68](https://github.com/okou-ai/okou/commit/022ac688820391243d31429bbaeda7d423eacac5))

## [0.15.1](https://github.com/okou-ai/okou/compare/guest-contracts-v0.15.0...guest-contracts-v0.15.1) (2026-09-21)

## [0.15.0](https://github.com/okou-ai/okou/compare/guest-contracts-v0.14.24...guest-contracts-v0.15.0) (2026-09-21)


### Features

* **runner:** report which guard rejected oom containment ([#35745](https://github.com/okou-ai/okou/issues/35745)) ([764e859](https://github.com/okou-ai/okou/commit/764e8598cf83dc1750a3a1b9fc6dbac35be2e362)), closes [#35725](https://github.com/okou-ai/okou/issues/35725)

## [0.14.24](https://github.com/okou-ai/okou/compare/guest-contracts-v0.14.23...guest-contracts-v0.14.24) (2026-09-20)


### Bug Fixes

* update active github organization references ([#35650](https://github.com/okou-ai/okou/issues/35650)) ([1b873ca](https://github.com/okou-ai/okou/commit/1b873ca87c511fa30284eeb3232b92f4001a2d57))

## [0.14.23](https://github.com/okou-ai/okou/compare/guest-contracts-v0.14.22...guest-contracts-v0.14.23) (2026-09-20)


### Refactoring

* **api:** remove durable pi inference and its sandbox switch ([#35599](https://github.com/okou-ai/okou/issues/35599)) ([4ad646b](https://github.com/okou-ai/okou/commit/4ad646b42ead7c91fab8861220f1fef818071d99))


### Performance Improvements

* **runner:** observe storage history overlap eligibility ([#35567](https://github.com/okou-ai/okou/issues/35567)) ([14a43e3](https://github.com/okou-ai/okou/commit/14a43e3202e1f74771be2e88821982983c200e9f))

## [0.14.22](https://github.com/okou-ai/okou/compare/guest-contracts-v0.14.21...guest-contracts-v0.14.22) (2026-09-20)


### Bug Fixes

* classify codex access-program rejections ([#35512](https://github.com/okou-ai/okou/issues/35512)) ([fc5e3a2](https://github.com/okou-ai/okou/commit/fc5e3a213970835ae0a5108f4943c0f34d1cadd2))

## [0.14.21](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.20...guest-contracts-v0.14.21) (2026-09-19)

## [0.14.20](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.19...guest-contracts-v0.14.20) (2026-09-18)

## [0.14.19](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.18...guest-contracts-v0.14.19) (2026-09-18)

## [0.14.18](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.17...guest-contracts-v0.14.18) (2026-09-18)

## [0.14.17](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.16...guest-contracts-v0.14.17) (2026-09-18)

## [0.14.16](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.15...guest-contracts-v0.14.16) (2026-09-17)


### Bug Fixes

* **pi:** authenticate deferred handoff in guest ([#34845](https://github.com/vm0-ai/okou/issues/34845)) ([2562612](https://github.com/vm0-ai/okou/commit/2562612020484e515569c2cb78d11f672b5bff5d))

## [0.14.15](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.14...guest-contracts-v0.14.15) (2026-09-17)


### Performance Improvements

* **runner:** retain decoded cache hits in large storage plans ([#34747](https://github.com/vm0-ai/okou/issues/34747)) ([d170bf9](https://github.com/vm0-ai/okou/commit/d170bf9b7b92f028bf6803e4912d2176798dab42))

## [0.14.14](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.13...guest-contracts-v0.14.14) (2026-09-16)

## [0.14.13](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.12...guest-contracts-v0.14.13) (2026-09-16)


### Bug Fixes

* **pi:** stop retries after provider queue expiry ([#34531](https://github.com/vm0-ai/okou/issues/34531)) ([38285ac](https://github.com/vm0-ai/okou/commit/38285acb5a5aa77c2e31c81ef37235dfedc6e2b5))

## [0.14.12](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.11...guest-contracts-v0.14.12) (2026-09-16)


### Bug Fixes

* **pi:** preserve causal transport failure diagnostics ([#34505](https://github.com/vm0-ai/okou/issues/34505)) ([9ae5a27](https://github.com/vm0-ai/okou/commit/9ae5a2748353914dce8bcf983dac554f7ae5a4af))
* **runner:** classify contained tool oom as informational ([#34520](https://github.com/vm0-ai/okou/issues/34520)) ([02e789d](https://github.com/vm0-ai/okou/commit/02e789d0129298079e23570bc319c5c0557a2d77))

## [0.14.11](https://github.com/vm0-ai/okou/compare/guest-contracts-v0.14.10...guest-contracts-v0.14.11) (2026-09-16)

## [0.14.10](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.9...guest-contracts-v0.14.10) (2026-09-15)


### Bug Fixes

* **runner:** admit decoded skills beside staged instructions ([#34425](https://github.com/vm0-ai/vm0/issues/34425)) ([a889f9e](https://github.com/vm0-ai/vm0/commit/a889f9e9156c7c3f073e1cdedf313bb37bc1d7e3))

## [0.14.9](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.8...guest-contracts-v0.14.9) (2026-09-15)


### Bug Fixes

* **runner:** protect native runtime memory from tool reclaim ([#34398](https://github.com/vm0-ai/vm0/issues/34398)) ([756b6bc](https://github.com/vm0-ai/vm0/commit/756b6bce47a0a4b341359971ebc7ae9a4c24c62e))

## [0.14.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.7...guest-contracts-v0.14.8) (2026-09-15)


### Bug Fixes

* distinguish balance ownership and localize run errors ([#34251](https://github.com/vm0-ai/vm0/issues/34251)) ([0367d97](https://github.com/vm0-ai/vm0/commit/0367d976a87fe1251fcb9b6cfe545a8b24e4f2b6))

## [0.14.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.6...guest-contracts-v0.14.7) (2026-09-15)


### Bug Fixes

* **pi:** preserve codex rate-limit diagnostics ([#34266](https://github.com/vm0-ai/vm0/issues/34266)) ([48cb88f](https://github.com/vm0-ai/vm0/commit/48cb88fe5c6a70dd6519565211de55b710fee3af))


### Performance Improvements

* **runner:** persist extracted storage files for cache-hit delivery ([#33976](https://github.com/vm0-ai/vm0/issues/33976)) ([b961911](https://github.com/vm0-ai/vm0/commit/b961911d0516fbdc06d3e8387bedb0653eee5ea9))

## [0.14.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.5...guest-contracts-v0.14.6) (2026-09-15)

## [0.14.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.4...guest-contracts-v0.14.5) (2026-09-14)


### Refactoring

* **rust:** unify http failure attempt diagnostics ([#33946](https://github.com/vm0-ai/vm0/issues/33946)) ([394a3c3](https://github.com/vm0-ai/vm0/commit/394a3c3615d2b2485646f50f718f6cb28fb48c71))

## [0.14.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.3...guest-contracts-v0.14.4) (2026-09-11)

## [0.14.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.2...guest-contracts-v0.14.3) (2026-09-11)


### Bug Fixes

* **guest-agent:** keep oom evidence waits off tokio workers ([#33396](https://github.com/vm0-ai/vm0/issues/33396)) ([0c7a535](https://github.com/vm0-ai/vm0/commit/0c7a535c995853acc1226a0c9815baecc3f0b870))

## [0.14.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.1...guest-contracts-v0.14.2) (2026-09-10)

## [0.14.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.14.0...guest-contracts-v0.14.1) (2026-09-10)


### Bug Fixes

* **guest-control:** classify oom metadata apart from terminal diagnostics ([#33238](https://github.com/vm0-ai/vm0/issues/33238)) ([7e0a677](https://github.com/vm0-ai/vm0/commit/7e0a67723010f1088d5365e8dcce1801217e772c))

## [0.14.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.8...guest-contracts-v0.14.0) (2026-09-09)


### Features

* **guest-control:** attribute storage apply resource usage ([#32907](https://github.com/vm0-ai/vm0/issues/32907)) ([65cd810](https://github.com/vm0-ai/vm0/commit/65cd810030c0eac6a5e8e1a377f4562f2cb58c48))

## [0.13.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.7...guest-contracts-v0.13.8) (2026-09-09)


### Documentation

* **rust:** correct memory_max_events counter semantics ([#32892](https://github.com/vm0-ai/vm0/issues/32892)) ([a3a0584](https://github.com/vm0-ai/vm0/commit/a3a0584bf74c850cfcfc6c64820030bf3ded4c11))

## [0.13.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.6...guest-contracts-v0.13.7) (2026-09-09)


### Bug Fixes

* **guest:** preserve bounded oom evidence before cleanup ([#32845](https://github.com/vm0-ai/vm0/issues/32845)) ([075ccba](https://github.com/vm0-ai/vm0/commit/075ccbaaf8f90231687267218ef1e77d05771d3a))

## [0.13.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.5...guest-contracts-v0.13.6) (2026-09-08)


### Performance Improvements

* **runner:** reduce workspace mount helper process fanout ([#32704](https://github.com/vm0-ai/vm0/issues/32704)) ([6948274](https://github.com/vm0-ai/vm0/commit/69482746ed271dfbce548e7a32ec86869d144172))

## [0.13.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.4...guest-contracts-v0.13.5) (2026-09-08)

## [0.13.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.3...guest-contracts-v0.13.4) (2026-09-08)

## [0.13.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.2...guest-contracts-v0.13.3) (2026-09-08)

## [0.13.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.1...guest-contracts-v0.13.2) (2026-09-08)


### Documentation

* **guest-contracts:** document read helper directory side effects ([#32476](https://github.com/vm0-ai/vm0/issues/32476)) ([1070d0e](https://github.com/vm0-ai/vm0/commit/1070d0e6e2cebebfd415d6618210fa83b1e91cd2))

## [0.13.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.13.0...guest-contracts-v0.13.1) (2026-09-07)


### Refactoring

* **rust:** align workspace crate names with responsibilities ([#32307](https://github.com/vm0-ai/vm0/issues/32307)) ([39d81ce](https://github.com/vm0-ai/vm0/commit/39d81cedeb3c324ea48c3190e47ffb6c63bb28d9))

## [0.13.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.35...guest-contracts-v0.13.0) (2026-09-07)


### Features

* **rpc:** add generic guest-to-runner transport and sandbox fencing ([#32161](https://github.com/vm0-ai/vm0/issues/32161)) ([847d733](https://github.com/vm0-ai/vm0/commit/847d733315462a73b0aae20f992737b9df289bf9))

## [0.12.35](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.34...guest-contracts-v0.12.35) (2026-09-05)

## [0.12.34](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.33...guest-contracts-v0.12.34) (2026-09-05)

## [0.12.33](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.32...guest-contracts-v0.12.33) (2026-09-05)

## [0.12.32](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.31...guest-contracts-v0.12.32) (2026-09-04)


### Refactoring

* **agent:** centralize cli framework selector parsing ([#31768](https://github.com/vm0-ai/vm0/issues/31768)) ([b98056f](https://github.com/vm0-ai/vm0/commit/b98056feab6c029fc4de1e61e4dcaf6e4d9fda94))

## [0.12.31](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.30...guest-contracts-v0.12.31) (2026-09-04)


### Bug Fixes

* **chat:** preserve structured runner timeout recovery ([#31711](https://github.com/vm0-ai/vm0/issues/31711)) ([1a6f7d2](https://github.com/vm0-ai/vm0/commit/1a6f7d27e30421af781efa7ac3025e46e39286dd))

## [0.12.30](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.29...guest-contracts-v0.12.30) (2026-09-04)


### Documentation

* **rust:** clarify optional storage id on writeback manifest entries ([#31583](https://github.com/vm0-ai/vm0/issues/31583)) ([0ec28e6](https://github.com/vm0-ai/vm0/commit/0ec28e6947bdb647d1ad80f734b99cf2e5ed14a6))

## [0.12.29](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.28...guest-contracts-v0.12.29) (2026-09-03)

## [0.12.28](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.27...guest-contracts-v0.12.28) (2026-09-03)


### Bug Fixes

* **guest-agent:** classify oversized codex turn inputs ([#31404](https://github.com/vm0-ai/vm0/issues/31404)) ([8cf7f4b](https://github.com/vm0-ai/vm0/commit/8cf7f4b60fde6c4c8239ff27f27a9cc24e90f124))

## [0.12.27](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.26...guest-contracts-v0.12.27) (2026-09-03)

## [0.12.26](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.25...guest-contracts-v0.12.26) (2026-09-03)


### Refactoring

* **rust:** centralize guest binary paths ([#31298](https://github.com/vm0-ai/vm0/issues/31298)) ([73e59f8](https://github.com/vm0-ai/vm0/commit/73e59f8d4d7337226d3143e2ca688e124878372f))

## [0.12.25](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.24...guest-contracts-v0.12.25) (2026-09-03)


### Refactoring

* **runtime:** retire vm0 environment ownership wildcard ([#31251](https://github.com/vm0-ai/vm0/issues/31251)) ([0a13b76](https://github.com/vm0-ai/vm0/commit/0a13b762139fbaccae9a3324aab1baed71ca7b22))

## [0.12.24](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.23...guest-contracts-v0.12.24) (2026-09-02)


### Refactoring

* **runtime:** reclassify run payload field identifiers ([#31244](https://github.com/vm0-ai/vm0/issues/31244)) ([3b475f2](https://github.com/vm0-ai/vm0/commit/3b475f25121716295b2edcfefe3d4c9143c6d671))
* **runtime:** remove retired working-directory environment tombstone ([#31239](https://github.com/vm0-ai/vm0/issues/31239)) ([9fbce0e](https://github.com/vm0-ai/vm0/commit/9fbce0e91a45dda92802f927d8a31539876d3f97))

## [0.12.23](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.22...guest-contracts-v0.12.23) (2026-09-02)


### Refactoring

* **runtime:** remove retired process-containment alias tombstones ([#31231](https://github.com/vm0-ai/vm0/issues/31231)) ([6947bad](https://github.com/vm0-ai/vm0/commit/6947badf5b8d81c81d3795796d49abf708aa710e))

## [0.12.22](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.21...guest-contracts-v0.12.22) (2026-09-02)


### Bug Fixes

* **runner:** report authoritative provider failure reasons ([#31163](https://github.com/vm0-ai/vm0/issues/31163)) ([b84e233](https://github.com/vm0-ai/vm0/commit/b84e2334f9e370b59a299b00250fc037d90538dd))


### Refactoring

* **runtime:** remove retired API URL alias tombstones ([#31209](https://github.com/vm0-ai/vm0/issues/31209)) ([e57170e](https://github.com/vm0-ai/vm0/commit/e57170e30c73c68188ce035caba4176874e716c2))

## [0.12.21](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.20...guest-contracts-v0.12.21) (2026-09-02)


### Refactoring

* **rust:** share run artifact payload contract ([#31153](https://github.com/vm0-ai/vm0/issues/31153)) ([16c79bb](https://github.com/vm0-ai/vm0/commit/16c79bb75648f4b2def7b28ae0b1aadff326941c))

## [0.12.20](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.19...guest-contracts-v0.12.20) (2026-09-02)


### Refactoring

* **rust:** centralize cli stderr diagnostic policy ([#30984](https://github.com/vm0-ai/vm0/issues/30984)) ([7f3d97c](https://github.com/vm0-ai/vm0/commit/7f3d97cc84f939ba04be5d9242349fdccfaf368b))

## [0.12.19](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.18...guest-contracts-v0.12.19) (2026-09-01)


### Performance Improvements

* **runner:** specialize reused codex cleanup lifecycle ([#30888](https://github.com/vm0-ai/vm0/issues/30888)) ([5941c94](https://github.com/vm0-ai/vm0/commit/5941c9474fb6f1389a6ca9d3c92e99a3af59b98a))

## [0.12.18](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.17...guest-contracts-v0.12.18) (2026-09-01)


### Bug Fixes

* retain heartbeat control-path diagnostics ([#30849](https://github.com/vm0-ai/vm0/issues/30849)) ([8ee4d2d](https://github.com/vm0-ai/vm0/commit/8ee4d2d6043a5e15173ace032347366645c254b1))

## [0.12.17](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.16...guest-contracts-v0.12.17) (2026-09-01)


### Refactoring

* **rust:** share environment-key diagnostic sanitizer ([#30750](https://github.com/vm0-ai/vm0/issues/30750)) ([d7d08f2](https://github.com/vm0-ai/vm0/commit/d7d08f2b128021bf9ee3a6d352fffc1c344c5f5d))

## [0.12.16](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.15...guest-contracts-v0.12.16) (2026-09-01)


### Refactoring

* **runtime:** require canonical platform environment ([#30728](https://github.com/vm0-ai/vm0/issues/30728)) ([aaf4999](https://github.com/vm0-ai/vm0/commit/aaf49990f7b94eca4615242555bbf131986373cb))

## [0.12.15](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.14...guest-contracts-v0.12.15) (2026-09-01)


### Performance Improvements

* **runner:** launch reuse identity verifier without shell ([#30644](https://github.com/vm0-ai/vm0/issues/30644)) ([3ea790e](https://github.com/vm0-ai/vm0/commit/3ea790e5a8bca85854debfe537a89a66c4520445))

## [0.12.14](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.13...guest-contracts-v0.12.14) (2026-08-30)


### Refactoring

* **guest:** retire api url root legacy reader ([#30293](https://github.com/vm0-ai/vm0/issues/30293)) ([acf0976](https://github.com/vm0-ai/vm0/commit/acf09762659b1c0c112e51948b2dda9670fe5240))
* **guest:** retire timing tuning legacy readers ([#30303](https://github.com/vm0-ai/vm0/issues/30303)) ([27477c4](https://github.com/vm0-ai/vm0/commit/27477c4cea651fc86fbea0194bd438946e6581ad))

## [0.12.13](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.12...guest-contracts-v0.12.13) (2026-08-30)


### Refactoring

* **guest:** retire api token legacy reader ([#30292](https://github.com/vm0-ai/vm0/issues/30292)) ([7d0c3ad](https://github.com/vm0-ai/vm0/commit/7d0c3ad45d1361c0ee6463f8cc46feb00780e8f4))
* **guest:** retire execution timeout legacy reader ([#30301](https://github.com/vm0-ai/vm0/issues/30301)) ([e5fba4b](https://github.com/vm0-ai/vm0/commit/e5fba4b8fa0ed5c1a769e71ac40053798c08abd7)), closes [#30289](https://github.com/vm0-ai/vm0/issues/30289) [#28914](https://github.com/vm0-ai/vm0/issues/28914)
* **guest:** retire private payload legacy readers ([#30307](https://github.com/vm0-ai/vm0/issues/30307)) ([1059893](https://github.com/vm0-ai/vm0/commit/10598930135c5e6def894ae799064a5ef794d2c1))

## [0.12.12](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.11...guest-contracts-v0.12.12) (2026-08-30)


### Refactoring

* **guest:** cut managed CLI API URL writer to canonical alias ([#30285](https://github.com/vm0-ai/vm0/issues/30285)) ([a9a071e](https://github.com/vm0-ai/vm0/commit/a9a071e78fb317292b8c712f2b5543949dcb5982)), closes [#30277](https://github.com/vm0-ai/vm0/issues/30277) [#28914](https://github.com/vm0-ai/vm0/issues/28914)
* **guest:** retire legacy tool cgroup reader ([#30278](https://github.com/vm0-ai/vm0/issues/30278)) ([416b413](https://github.com/vm0-ai/vm0/commit/416b41325cd6a19c62e4f006b7ef7a4af2aca4cb)), closes [#30276](https://github.com/vm0-ai/vm0/issues/30276) [#28914](https://github.com/vm0-ai/vm0/issues/28914)

## [0.12.11](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.10...guest-contracts-v0.12.11) (2026-08-29)


### Refactoring

* **runner:** finish vm-to-sandbox terminology cleanup ([#30171](https://github.com/vm0-ai/vm0/issues/30171)) ([22d9b2e](https://github.com/vm0-ai/vm0/commit/22d9b2ebfdb9f9d3910eb8b30f8d2679aaed3081))

## [0.12.10](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.9...guest-contracts-v0.12.10) (2026-08-28)


### Refactoring

* **guest-agent:** remove legacy root cgroup readers ([#30112](https://github.com/vm0-ai/vm0/issues/30112)) ([8d594fa](https://github.com/vm0-ai/vm0/commit/8d594fa8ce223e5040a0c0edcfae2aacf1a03307)), closes [#30103](https://github.com/vm0-ai/vm0/issues/30103) [#28914](https://github.com/vm0-ai/vm0/issues/28914)
* **runner:** cut guest API URL writer to canonical alias ([#30105](https://github.com/vm0-ai/vm0/issues/30105)) ([f3bb3c5](https://github.com/vm0-ai/vm0/commit/f3bb3c589879d6782f7942afff00b8e9af242706))

## [0.12.9](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.8...guest-contracts-v0.12.9) (2026-08-28)


### Documentation

* **rust:** document active-input payload size responsibility ([#30080](https://github.com/vm0-ai/vm0/issues/30080)) ([dbceaf5](https://github.com/vm0-ai/vm0/commit/dbceaf5c1617ffff16b5e0fdd43170e09853a7f4))

## [0.12.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.7...guest-contracts-v0.12.8) (2026-08-28)


### Refactoring

* **runner:** cut sandbox metadata writers to canonical aliases ([#30066](https://github.com/vm0-ai/vm0/issues/30066)) ([237f6a8](https://github.com/vm0-ai/vm0/commit/237f6a84c78087d2fe9a446f3c9c3d040a3f6365))
* **runner:** translate timing tuning writers to canonical aliases ([#30060](https://github.com/vm0-ai/vm0/issues/30060)) ([44f18e2](https://github.com/vm0-ai/vm0/commit/44f18e290973d5ea8c7cc5f34857e67091c4293b))

## [0.12.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.6...guest-contracts-v0.12.7) (2026-08-28)


### Refactoring

* **runner:** cut private payload writers to canonical aliases ([#30055](https://github.com/vm0-ai/vm0/issues/30055)) ([edbdda3](https://github.com/vm0-ai/vm0/commit/edbdda3db6a2553bdf047181becbf2f9a170b997))

## [0.12.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.5...guest-contracts-v0.12.6) (2026-08-28)


### Refactoring

* **runner:** cut api token writer to canonical alias ([#30025](https://github.com/vm0-ai/vm0/issues/30025)) ([0f1af83](https://github.com/vm0-ai/vm0/commit/0f1af83895de4965396672276f0b709f77190f64))
* **runner:** cut execution timeout writer to canonical alias ([#30020](https://github.com/vm0-ai/vm0/issues/30020)) ([89628c1](https://github.com/vm0-ai/vm0/commit/89628c1f22e6441c025a846859036281751776bd))

## [0.12.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.4...guest-contracts-v0.12.5) (2026-08-28)


### Refactoring

* **guest:** cut managed tool placement writer to canonical alias ([#30001](https://github.com/vm0-ai/vm0/issues/30001)) ([e8e1294](https://github.com/vm0-ai/vm0/commit/e8e129417a3e77e507f2892854f8291d71d97d8e)), closes [#29995](https://github.com/vm0-ai/vm0/issues/29995) [#28914](https://github.com/vm0-ai/vm0/issues/28914)

## [0.12.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.3...guest-contracts-v0.12.4) (2026-08-28)


### Refactoring

* **guest:** remove legacy mock binary path readers ([#29977](https://github.com/vm0-ai/vm0/issues/29977)) ([95df1fc](https://github.com/vm0-ai/vm0/commit/95df1fce63080ef61656f9d5e76b2c763fd2afdc)), closes [#29973](https://github.com/vm0-ai/vm0/issues/29973) [#28914](https://github.com/vm0-ai/vm0/issues/28914)
* **test:** cut mock path writers to canonical aliases ([#29949](https://github.com/vm0-ai/vm0/issues/29949)) ([3941a98](https://github.com/vm0-ai/vm0/commit/3941a9832964c22b647213509376be0fccb70683))

## [0.12.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.2...guest-contracts-v0.12.3) (2026-08-27)


### Refactoring

* **runtime:** cut root cgroup placement writers to canonical aliases ([#29917](https://github.com/vm0-ai/vm0/issues/29917)) ([ae935e6](https://github.com/vm0-ai/vm0/commit/ae935e632c1a1c1bee1bd3c014ca556370e59a4a))

## [0.12.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.1...guest-contracts-v0.12.2) (2026-08-27)


### Refactoring

* **rust:** make shared jsonl cli state backend-neutral ([#29895](https://github.com/vm0-ai/vm0/issues/29895)) ([0e0bc69](https://github.com/vm0-ai/vm0/commit/0e0bc69214f2717f37aa27064c1a1f5a1c8ae311))

## [0.12.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.12.0...guest-contracts-v0.12.1) (2026-08-27)

## [0.12.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.23...guest-contracts-v0.12.0) (2026-08-26)


### Features

* **cli:** show connector accounts used by current run ([#29523](https://github.com/vm0-ai/vm0/issues/29523)) ([3d1ce4e](https://github.com/vm0-ai/vm0/commit/3d1ce4e549aa7a2405aa83d76e6794a0f4f4f587))

## [0.11.23](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.22...guest-contracts-v0.11.23) (2026-08-26)


### Bug Fixes

* **agent:** preserve original shell commands in tool events ([#29475](https://github.com/vm0-ai/vm0/issues/29475)) ([238051b](https://github.com/vm0-ai/vm0/commit/238051b2011fbd6d790c34b81e4f476d9a107830))
* **vsock:** bound file write response waits ([#29455](https://github.com/vm0-ai/vm0/issues/29455)) ([f9d9692](https://github.com/vm0-ai/vm0/commit/f9d9692d06e8f9574d2888397e0ab38ec2adc029))

## [0.11.22](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.21...guest-contracts-v0.11.22) (2026-08-25)


### Refactoring

* **guest:** dual-read mock binary path aliases ([#29385](https://github.com/vm0-ai/vm0/issues/29385)) ([15e79f4](https://github.com/vm0-ai/vm0/commit/15e79f42c3522856c4debe98c19af6b47bf54a30))

## [0.11.21](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.20...guest-contracts-v0.11.21) (2026-08-25)


### Refactoring

* **guest-agent:** dual-read api backend url aliases ([#29369](https://github.com/vm0-ai/vm0/issues/29369)) ([84295ac](https://github.com/vm0-ai/vm0/commit/84295ac0c3d66185b90d59fc6afa3f79903aac9a))

## [0.11.20](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.19...guest-contracts-v0.11.20) (2026-08-25)


### Refactoring

* **guest-agent:** dual-read tuning environment aliases ([#29329](https://github.com/vm0-ai/vm0/issues/29329)) ([d5dbae8](https://github.com/vm0-ai/vm0/commit/d5dbae8abbb4141eb10bb22ab3a8d588628b1e7c))

## [0.11.19](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.18...guest-contracts-v0.11.19) (2026-08-25)


### Refactoring

* **guest-agent:** dual-read execution timeout aliases ([#29229](https://github.com/vm0-ai/vm0/issues/29229)) ([c27e3fa](https://github.com/vm0-ai/vm0/commit/c27e3fa6ca856a65ef8d4b195f7da91dbf86942a))

## [0.11.18](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.17...guest-contracts-v0.11.18) (2026-08-24)


### Refactoring

* **runtime:** dual-read cgroup placement environment aliases ([#29081](https://github.com/vm0-ai/vm0/issues/29081)) ([7beb4d5](https://github.com/vm0-ai/vm0/commit/7beb4d545bef801b7dd0bd2c107829869cd022ed))
* **runtime:** dual-read guest runtime directory aliases ([#29101](https://github.com/vm0-ai/vm0/issues/29101)) ([3bb5b28](https://github.com/vm0-ai/vm0/commit/3bb5b2807090c3cf48650b917ccca00bdb44f370))
* **runtime:** dual-read private payload file env aliases ([#29082](https://github.com/vm0-ai/vm0/issues/29082)) ([e400e00](https://github.com/vm0-ai/vm0/commit/e400e0058cd63cc18b478ad807da42f9b5bb5e74))
* **runtime:** dual-read resume session environment aliases ([#29069](https://github.com/vm0-ai/vm0/issues/29069)) ([6dd54e9](https://github.com/vm0-ai/vm0/commit/6dd54e909a8607421344e758adcb887f72f8f0de))

## [0.11.17](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.16...guest-contracts-v0.11.17) (2026-08-24)


### Refactoring

* **guest-agent:** dual-read api token environment aliases ([#29062](https://github.com/vm0-ai/vm0/issues/29062)) ([1f21af7](https://github.com/vm0-ai/vm0/commit/1f21af778ef9513a49ee40de8e6176aba08e80ac))

## [0.11.16](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.15...guest-contracts-v0.11.16) (2026-08-24)


### Refactoring

* **runtime:** dual-read run metadata env aliases ([#29022](https://github.com/vm0-ai/vm0/issues/29022)) ([928d53b](https://github.com/vm0-ai/vm0/commit/928d53b17819c1c82f76da3aa8e4e672c69431d1))
* **runtime:** reserve okou namespace in cloud execution ([#29040](https://github.com/vm0-ai/vm0/issues/29040)) ([233bc7e](https://github.com/vm0-ai/vm0/commit/233bc7eb29e9c03b4391e91f1fe15ce48d576de6))

## [0.11.15](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.14...guest-contracts-v0.11.15) (2026-08-24)


### Bug Fixes

* **guest-agent:** keep claude appended prompts out of argv ([#28838](https://github.com/vm0-ai/vm0/issues/28838)) ([0bd96d6](https://github.com/vm0-ai/vm0/commit/0bd96d69d6b9121e37232080a35111550f709424))

## [0.11.14](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.13...guest-contracts-v0.11.14) (2026-08-23)


### Bug Fixes

* **rust:** align mock codex rollout paths ([#28692](https://github.com/vm0-ai/vm0/issues/28692)) ([59ecfdb](https://github.com/vm0-ai/vm0/commit/59ecfdbbf4a1402dc5fc85ee460ef88cb0a26e55))

## [0.11.13](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.12...guest-contracts-v0.11.13) (2026-08-21)


### Bug Fixes

* **runner:** isolate shell tool oom cleanup ([#28391](https://github.com/vm0-ai/vm0/issues/28391)) ([ffb0332](https://github.com/vm0-ai/vm0/commit/ffb03327e60854d4e5e541b34a2f3423cfcee6f2))

## [0.11.12](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.11...guest-contracts-v0.11.12) (2026-08-20)


### Bug Fixes

* **events:** preserve timeout and connect observations ([#28397](https://github.com/vm0-ai/vm0/issues/28397)) ([c3d536e](https://github.com/vm0-ai/vm0/commit/c3d536eab61fca8e2006a7664a982b993537db00))
* **guest-agent:** classify mid-response failures ([#28393](https://github.com/vm0-ai/vm0/issues/28393)) ([4ca21bd](https://github.com/vm0-ai/vm0/commit/4ca21bdbe47a2ce99f34c343b074f83c45775483))
* surface claude terms acceptance failures ([#28314](https://github.com/vm0-ai/vm0/issues/28314)) ([dc0674c](https://github.com/vm0-ai/vm0/commit/dc0674cd33b9b5ec44e592814c4f7b0c3d952575))

## [0.11.11](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.10...guest-contracts-v0.11.11) (2026-08-18)


### Documentation

* **rust:** align pi launch contract docs with schema v2 ([#27851](https://github.com/vm0-ai/vm0/issues/27851)) ([b42e81c](https://github.com/vm0-ai/vm0/commit/b42e81ca8080bbffc3d2d79a4566b8b2d766eceb))


### Refactoring

* **rust:** neutralize session-history identity type names ([#27895](https://github.com/vm0-ai/vm0/issues/27895)) ([fff9b30](https://github.com/vm0-ai/vm0/commit/fff9b3074cc4e590b2fdb4318da515fcc4605a70))

## [0.11.10](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.9...guest-contracts-v0.11.10) (2026-08-17)


### Refactoring

* **rust:** centralize workload cgroup events ([#27747](https://github.com/vm0-ai/vm0/issues/27747)) ([e25a143](https://github.com/vm0-ai/vm0/commit/e25a1432fe660498f8a4de977c0c07a5ed969080))

## [0.11.9](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.8...guest-contracts-v0.11.9) (2026-08-16)


### Refactoring

* **runner:** unify reuse-preparation exit status ownership ([#27559](https://github.com/vm0-ai/vm0/issues/27559)) ([54c4459](https://github.com/vm0-ai/vm0/commit/54c44592c0f9936f227d0e10a493085230f77350))

## [0.11.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.7...guest-contracts-v0.11.8) (2026-08-15)


### Bug Fixes

* **guest-agent:** remove session history marker authority ([#27284](https://github.com/vm0-ai/vm0/issues/27284)) ([1bf8617](https://github.com/vm0-ai/vm0/commit/1bf8617d3a04b6beccba5f81795d57476e728ffe))

## [0.11.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.6...guest-contracts-v0.11.7) (2026-08-14)


### Refactoring

* **pi:** use official resources and jsonl sessions ([#27288](https://github.com/vm0-ai/vm0/issues/27288)) ([b287f72](https://github.com/vm0-ai/vm0/commit/b287f7270f0fd0613adff61ab91289b73e39e7f6))

## [0.11.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.5...guest-contracts-v0.11.6) (2026-08-14)


### Bug Fixes

* **runner:** preserve runs after tool process oom ([#27272](https://github.com/vm0-ai/vm0/issues/27272)) ([bdba0d6](https://github.com/vm0-ai/vm0/commit/bdba0d6cfb57fec9f7193a02ab93dbf7b7074ea9))

## [0.11.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.4...guest-contracts-v0.11.5) (2026-08-14)


### Bug Fixes

* **runner:** let guest reclaim memory before workload oom ([#27206](https://github.com/vm0-ai/vm0/issues/27206)) ([d8bd1c7](https://github.com/vm0-ai/vm0/commit/d8bd1c7471c220f8595edcb64dde3e70840d4467))

## [0.11.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.3...guest-contracts-v0.11.4) (2026-08-14)


### Bug Fixes

* **runner:** disable workload memory.high reclaim ([#27126](https://github.com/vm0-ai/vm0/issues/27126)) ([24743ab](https://github.com/vm0-ai/vm0/commit/24743ab1a9901f769ee07a40cffea63c2a516e37))

## [0.11.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.2...guest-contracts-v0.11.3) (2026-08-14)


### Refactoring

* **pi:** build the pi prompt inside the sandbox ([#27036](https://github.com/vm0-ai/vm0/issues/27036)) ([1e248af](https://github.com/vm0-ai/vm0/commit/1e248afd1118468a8950f81c668d65b27fe6f429))

## [0.11.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.1...guest-contracts-v0.11.2) (2026-08-13)


### Refactoring

* **rust:** share active-input control payload contract ([#26950](https://github.com/vm0-ai/vm0/issues/26950)) ([403bfd8](https://github.com/vm0-ai/vm0/commit/403bfd8f08fcd272d7c39df9149b1aa9124dca42))

## [0.11.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.11.0...guest-contracts-v0.11.1) (2026-08-13)


### Bug Fixes

* **runner:** preserve guest control headroom under workload pressure ([#26683](https://github.com/vm0-ai/vm0/issues/26683)) ([789adcd](https://github.com/vm0-ai/vm0/commit/789adcd9e7a35dc545ae660f4b5a55d802ea854f))

## [0.11.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.10.0...guest-contracts-v0.11.0) (2026-08-13)


### Features

* **runner:** migrate pi child environment to okou ([#26810](https://github.com/vm0-ai/vm0/issues/26810)) ([9c54e70](https://github.com/vm0-ai/vm0/commit/9c54e70777750b608dad06fde2a44a5a08f9796b))


### Refactoring

* **guest:** centralize private file replacement ([#26786](https://github.com/vm0-ai/vm0/issues/26786)) ([b12cef8](https://github.com/vm0-ai/vm0/commit/b12cef89edbcdf0f9748dba40f3ebe99bfb3fbe5))

## [0.10.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.9.2...guest-contracts-v0.10.0) (2026-08-13)


### Features

* **runner:** migrate run identity env to okou ([#26796](https://github.com/vm0-ai/vm0/issues/26796)) ([88850c3](https://github.com/vm0-ai/vm0/commit/88850c33b9bb20018d9e0fd12097cc5eb7fb2bde))

## [0.9.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.9.1...guest-contracts-v0.9.2) (2026-08-12)


### Refactoring

* **pi:** persist sandbox sessions in native sqlite ([#26555](https://github.com/vm0-ai/vm0/issues/26555)) ([9ed505e](https://github.com/vm0-ai/vm0/commit/9ed505e1c567ff019d521fac167700c2b390cffe))

## [0.9.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.9.0...guest-contracts-v0.9.1) (2026-08-12)


### Refactoring

* **rust:** centralize guest stdout framing limits ([#26648](https://github.com/vm0-ai/vm0/issues/26648)) ([962e753](https://github.com/vm0-ai/vm0/commit/962e7532f4e8d319fb05b096bdbfca85431731ed))

## [0.9.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.8.0...guest-contracts-v0.9.0) (2026-08-11)


### Features

* **runner:** enable durable active-input delivery ([#26392](https://github.com/vm0-ai/vm0/issues/26392)) ([6225b5e](https://github.com/vm0-ai/vm0/commit/6225b5e85da2833f011830d21498744893b2f625))

## [0.8.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.7.1...guest-contracts-v0.8.0) (2026-08-11)


### Features

* **guest:** persist active-input acceptance receipts ([#26191](https://github.com/vm0-ai/vm0/issues/26191)) ([f6ede96](https://github.com/vm0-ai/vm0/commit/f6ede96f136515283ec1f76d380cc3c835f85420))

## [0.7.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.7.0...guest-contracts-v0.7.1) (2026-08-10)


### Bug Fixes

* **runner:** preserve sidecar export failure causes ([#25999](https://github.com/vm0-ai/vm0/issues/25999)) ([76c5c0a](https://github.com/vm0-ai/vm0/commit/76c5c0a8470eecbce17615134b3a6f6c306a98a9))

## [0.7.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.6.1...guest-contracts-v0.7.0) (2026-08-09)


### Features

* persist and display runner reuse outcomes ([#25942](https://github.com/vm0-ai/vm0/issues/25942)) ([90f8d8f](https://github.com/vm0-ai/vm0/commit/90f8d8ffb713f7f99acd8377b8cba26a91504d0b))

## [0.6.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.6.0...guest-contracts-v0.6.1) (2026-08-09)


### Refactoring

* **pi:** replace handoff fallbacks with session polling ([#25906](https://github.com/vm0-ai/vm0/issues/25906)) ([66cbcad](https://github.com/vm0-ai/vm0/commit/66cbcada1c224b1c7541b6d7c90696d3733e53f8))

## [0.6.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.9...guest-contracts-v0.6.0) (2026-08-07)


### Features

* complete pi agent handoff end to end ([#25489](https://github.com/vm0-ai/vm0/issues/25489)) ([feeb1cb](https://github.com/vm0-ai/vm0/commit/feeb1cbc8e838b844945cf5efc3ed7e9820c10a4))


### Bug Fixes

* **runner:** materialize prune-eligible codex zstd history ([#25582](https://github.com/vm0-ai/vm0/issues/25582)) ([44df9f2](https://github.com/vm0-ai/vm0/commit/44df9f2c4dc9ec5640cc54316c944a8164f54a3f))

## [0.5.9](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.8...guest-contracts-v0.5.9) (2026-08-07)


### Refactoring

* **runner:** remove obsolete codex event fallbacks ([#25511](https://github.com/vm0-ai/vm0/issues/25511)) ([94e8703](https://github.com/vm0-ai/vm0/commit/94e87037eef09c503c7280070237483fafad69fa))

## [0.5.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.7...guest-contracts-v0.5.8) (2026-08-06)


### Refactoring

* **runner:** use codex app-server exclusively ([#25460](https://github.com/vm0-ai/vm0/issues/25460)) ([61b623a](https://github.com/vm0-ai/vm0/commit/61b623adffb6da6d16dd01355773ea342258b894))

## [0.5.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.6...guest-contracts-v0.5.7) (2026-08-05)


### Refactoring

* **rust:** centralize epoch-millisecond validation ([#25159](https://github.com/vm0-ai/vm0/issues/25159)) ([4780d82](https://github.com/vm0-ai/vm0/commit/4780d82181ac10f4f7bfaafc6b16e448f89f2860))

## [0.5.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.5...guest-contracts-v0.5.6) (2026-08-04)


### Refactoring

* canonicalize deepseek model provider ([#25030](https://github.com/vm0-ai/vm0/issues/25030)) ([c19ea0f](https://github.com/vm0-ai/vm0/commit/c19ea0fa2d196143ab899db3953904c814e2b016))

## [0.5.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.4...guest-contracts-v0.5.5) (2026-08-04)


### Bug Fixes

* **rust:** distinguish direct sigkill from escalation ([#24976](https://github.com/vm0-ai/vm0/issues/24976)) ([6aa72d7](https://github.com/vm0-ai/vm0/commit/6aa72d7955c92e9c5dc475e6060a00b703e1da63))

## [0.5.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.3...guest-contracts-v0.5.4) (2026-08-03)


### Refactoring

* **rust:** centralize base cli agent session id validation ([#24759](https://github.com/vm0-ai/vm0/issues/24759)) ([da34435](https://github.com/vm0-ai/vm0/commit/da34435c6747be672914e4651c29d0abd2b47936))

## [0.5.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.2...guest-contracts-v0.5.3) (2026-08-03)


### Documentation

* **rust:** clarify session history diagnostic semantics ([#24671](https://github.com/vm0-ai/vm0/issues/24671)) ([ecf6630](https://github.com/vm0-ai/vm0/commit/ecf6630d6185b03b6de7bc606259a730dff462b4))

## [0.5.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.1...guest-contracts-v0.5.2) (2026-08-02)


### Bug Fixes

* **runner:** distinguish sandbox reuse result causes ([#24562](https://github.com/vm0-ai/vm0/issues/24562)) ([3988072](https://github.com/vm0-ai/vm0/commit/3988072cba1e7e821f976598b1de7da3a6a22ee1))


### Refactoring

* **runner:** treat invalid resume sessions as pre-reuse failures ([#24568](https://github.com/vm0-ai/vm0/issues/24568)) ([a3e789f](https://github.com/vm0-ai/vm0/commit/a3e789f626155acb7f3fe280aa4fe60f4579f103))

## [0.5.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.5.0...guest-contracts-v0.5.1) (2026-08-01)


### Documentation

* **rust:** document storage manifest wire invariants ([#24434](https://github.com/vm0-ai/vm0/issues/24434)) ([6f8b85c](https://github.com/vm0-ai/vm0/commit/6f8b85c4390cc3238b0b59133cc2fd33126322f6))

## [0.5.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.7...guest-contracts-v0.5.0) (2026-07-30)


### Features

* **events:** report structured guest event delivery failures ([#23974](https://github.com/vm0-ai/vm0/issues/23974)) ([ebdf828](https://github.com/vm0-ai/vm0/commit/ebdf8280b7b961ebf8404790a15696a7338ecd6e))

## [0.4.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.6...guest-contracts-v0.4.7) (2026-07-30)


### Bug Fixes

* **guest-agent:** checkpoint user cancellations before completion ([#23899](https://github.com/vm0-ai/vm0/issues/23899)) ([ba905f6](https://github.com/vm0-ai/vm0/commit/ba905f65bb5f99fac077c236b4ca57175708ead5))

## [0.4.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.5...guest-contracts-v0.4.6) (2026-07-29)


### Bug Fixes

* **runner:** checkpoint sessions before job timeout ([#23734](https://github.com/vm0-ai/vm0/issues/23734)) ([15f44cc](https://github.com/vm0-ai/vm0/commit/15f44cc68e1387d5b18f604fea9c964a1557561d))

## [0.4.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.4...guest-contracts-v0.4.5) (2026-07-28)


### Refactoring

* **runner:** require canonical storage manifests ([#23550](https://github.com/vm0-ai/vm0/issues/23550)) ([cedc736](https://github.com/vm0-ai/vm0/commit/cedc736c5d46390ba0d145df5274359aff5330a6))

## [0.4.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.3...guest-contracts-v0.4.4) (2026-07-28)


### Bug Fixes

* **runner:** classify codex safety policy refusals ([#23391](https://github.com/vm0-ai/vm0/issues/23391)) ([a1d9986](https://github.com/vm0-ai/vm0/commit/a1d9986f1183067249dc168ba3643acdf05f79ca))

## [0.4.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.2...guest-contracts-v0.4.3) (2026-07-25)


### Bug Fixes

* **guest-agent:** classify oversized session history failures ([#23020](https://github.com/vm0-ai/vm0/issues/23020)) ([13b74f3](https://github.com/vm0-ai/vm0/commit/13b74f3d501b1e2f3be539969d3a9eb3479c7d3e))

## [0.4.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.1...guest-contracts-v0.4.2) (2026-07-25)


### Documentation

* **rust:** document private runtime file invariants ([#23000](https://github.com/vm0-ai/vm0/issues/23000)) ([200dd45](https://github.com/vm0-ai/vm0/commit/200dd45652429376a2729a09addb08dbc0167c1b))

## [0.4.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.4.0...guest-contracts-v0.4.1) (2026-07-23)


### Documentation

* **rust:** expose private path guarantees in guest-agent ([#22710](https://github.com/vm0-ai/vm0/issues/22710)) ([ef12e55](https://github.com/vm0-ai/vm0/commit/ef12e55e627b4e627c8efbcf30867bc493222785))

## [0.4.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.17...guest-contracts-v0.4.0) (2026-07-22)


### Features

* **runner:** accept canonical storage mount manifests ([#22546](https://github.com/vm0-ai/vm0/issues/22546)) ([d9cea3a](https://github.com/vm0-ai/vm0/commit/d9cea3a2f56de399b38ef9d1f004da740b699bbc))


### Bug Fixes

* **guest-agent:** bound stalled codex resume startup ([#22557](https://github.com/vm0-ai/vm0/issues/22557)) ([1bf198e](https://github.com/vm0-ai/vm0/commit/1bf198e0791884e807f70a2d08fff0b93b050698))

## [0.3.17](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.16...guest-contracts-v0.3.17) (2026-07-21)


### Performance Improvements

* align session-history sidecar capacity with resume limit ([#22392](https://github.com/vm0-ai/vm0/issues/22392)) ([6eee854](https://github.com/vm0-ai/vm0/commit/6eee8548718c69c4d46afe9b1ddcd8c7babcca59))

## [0.3.16](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.15...guest-contracts-v0.3.16) (2026-07-19)


### Bug Fixes

* **guest-agent:** bound ordinary cli stdout ingestion ([#22095](https://github.com/vm0-ai/vm0/issues/22095)) ([4641dd5](https://github.com/vm0-ai/vm0/commit/4641dd5e1340bb204866e0433eb4adbe5eb955f2))

## [0.3.15](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.14...guest-contracts-v0.3.15) (2026-07-17)


### Bug Fixes

* **vsock:** replace descendant process-group cleanup with exec cgroups ([#22013](https://github.com/vm0-ai/vm0/issues/22013)) ([302bf21](https://github.com/vm0-ai/vm0/commit/302bf216fac511a8fd6bf9c0c778cf8643f2374b))


### Performance Improvements

* **guest-agent:** bound cli event delivery buffering ([#22015](https://github.com/vm0-ai/vm0/issues/22015)) ([0bde876](https://github.com/vm0-ai/vm0/commit/0bde876b83ef7781a24deb495f68ebec5e78e1cf))

## [0.3.14](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.13...guest-contracts-v0.3.14) (2026-07-17)


### Documentation

* **rust:** clarify stack-dependent execve budget ([#21974](https://github.com/vm0-ai/vm0/issues/21974)) ([fb75eff](https://github.com/vm0-ai/vm0/commit/fb75eff67f38b2778427efbf9e501708b0ed616e))

## [0.3.13](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.12...guest-contracts-v0.3.13) (2026-07-16)


### Bug Fixes

* **runner:** classify oversized sidecars as unavailable ([#21877](https://github.com/vm0-ai/vm0/issues/21877)) ([d9fde61](https://github.com/vm0-ai/vm0/commit/d9fde61a0cce1579c4cf841e3e721aaf016eb537))

## [0.3.12](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.11...guest-contracts-v0.3.12) (2026-07-16)


### Bug Fixes

* **runner:** contain supervised run descendants ([#21780](https://github.com/vm0-ai/vm0/issues/21780)) ([23e961c](https://github.com/vm0-ai/vm0/commit/23e961ce1b30f45ec9786e30289d870f5f436762))

## [0.3.11](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.10...guest-contracts-v0.3.11) (2026-07-16)


### Bug Fixes

* describe zero scrape capabilities in agent context ([#21574](https://github.com/vm0-ai/vm0/issues/21574)) ([5d5b298](https://github.com/vm0-ai/vm0/commit/5d5b298b1396f2e4c1ee6873d429987fcb9df4cc))

## [0.3.10](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.9...guest-contracts-v0.3.10) (2026-07-15)


### Bug Fixes

* **runner:** qualify guest rootfs before idle reuse ([#21563](https://github.com/vm0-ai/vm0/issues/21563)) ([b9230c3](https://github.com/vm0-ai/vm0/commit/b9230c3bd213fb95777e0b5f84b17bbbbc3dd2e8))

## [0.3.9](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.8...guest-contracts-v0.3.9) (2026-07-13)


### Refactoring

* remove vm0 api url env ([#21215](https://github.com/vm0-ai/vm0/issues/21215)) ([6f0d6a9](https://github.com/vm0-ai/vm0/commit/6f0d6a9bdf80c0437d3ef529fd06eacd62a0c412))

## [0.3.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.7...guest-contracts-v0.3.8) (2026-07-10)


### Refactoring

* **runner:** introduce explicit storage plan and guest wire contract ([#20912](https://github.com/vm0-ai/vm0/issues/20912)) ([07f275c](https://github.com/vm0-ai/vm0/commit/07f275c8e04a9dcd6148f7d3075258b683e4ba2e))

## [0.3.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.6...guest-contracts-v0.3.7) (2026-07-09)


### Performance Improvements

* cache session history with workspace images ([#20733](https://github.com/vm0-ai/vm0/issues/20733)) ([d588e5a](https://github.com/vm0-ai/vm0/commit/d588e5a9aa6e67ca18199cd74cadfa7dd4d66418))

## [0.3.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.5...guest-contracts-v0.3.6) (2026-07-08)


### Bug Fixes

* add runner exit signal diagnostics ([#20674](https://github.com/vm0-ai/vm0/issues/20674)) ([bf46c07](https://github.com/vm0-ai/vm0/commit/bf46c07f8a9954576040760dfcfb3bb81ee2d1ea))


### Refactoring

* centralize guest private runtime file handling ([#20671](https://github.com/vm0-ai/vm0/issues/20671)) ([24ca30c](https://github.com/vm0-ai/vm0/commit/24ca30c56b4c9b657a3aad8da2affac5a49e5b4b))

## [0.3.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.4...guest-contracts-v0.3.5) (2026-07-08)


### Bug Fixes


## [0.3.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.3...guest-contracts-v0.3.4) (2026-07-05)


### Refactoring

* centralize run payload field validation ([#20225](https://github.com/vm0-ai/vm0/issues/20225)) ([8a293a7](https://github.com/vm0-ai/vm0/commit/8a293a762a48b4828780e8e99ca59e48ca915415))

## [0.3.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.2...guest-contracts-v0.3.3) (2026-07-03)


### Bug Fixes

* move runner bootstrap payloads out of env ([#19989](https://github.com/vm0-ai/vm0/issues/19989)) ([847d8d2](https://github.com/vm0-ai/vm0/commit/847d8d24372d84568133007db87c44a0ebd72b95))

## [0.3.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.1...guest-contracts-v0.3.2) (2026-07-01)


### Bug Fixes

* classify codex context window failures ([#19607](https://github.com/vm0-ai/vm0/issues/19607)) ([34ed0ac](https://github.com/vm0-ai/vm0/commit/34ed0ac9d29d81ffda52c5ccd6bf69915d5cc80c))

## [0.3.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.3.0...guest-contracts-v0.3.1) (2026-07-01)


### Bug Fixes

* align session history verification cap ([#19561](https://github.com/vm0-ai/vm0/issues/19561)) ([657cc42](https://github.com/vm0-ai/vm0/commit/657cc422cfe1e929e921a82e7bbd7ceec0d7861d))

## [0.3.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.10...guest-contracts-v0.3.0) (2026-06-30)


### Features

* enable codex local active input ([#19463](https://github.com/vm0-ai/vm0/issues/19463)) ([5a34420](https://github.com/vm0-ai/vm0/commit/5a34420314311d9a290c195f33539d8359303660))

## [0.2.10](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.9...guest-contracts-v0.2.10) (2026-06-30)


### Performance Improvements

* verify large session histories in guest ([#19386](https://github.com/vm0-ai/vm0/issues/19386)) ([a3f62a1](https://github.com/vm0-ai/vm0/commit/a3f62a1bd2b649e6d5dfe0a694894d020d196925))

## [0.2.9](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.8...guest-contracts-v0.2.9) (2026-06-29)


### Refactoring

* merge agent diagnostics into guest contracts ([#19317](https://github.com/vm0-ai/vm0/issues/19317)) ([e36a711](https://github.com/vm0-ai/vm0/commit/e36a71168939a1b692a1ab80005d984697a77fe4))

## [0.2.8](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.7...guest-contracts-v0.2.8) (2026-06-29)


### Bug Fixes

* declare guest-contracts serde dependencies ([#19291](https://github.com/vm0-ai/vm0/issues/19291)) ([8e739bc](https://github.com/vm0-ai/vm0/commit/8e739bc813a2eaa5dbeabbf24616a5ff0a3a34c9))

## [0.2.7](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.6...guest-contracts-v0.2.7) (2026-06-29)


### Performance Improvements

* park checkpointed session history identity ([#19270](https://github.com/vm0-ai/vm0/issues/19270)) ([e21745b](https://github.com/vm0-ai/vm0/commit/e21745be11c34b09052a27182971d4c48ab881c1))

## [0.2.6](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.5...guest-contracts-v0.2.6) (2026-06-27)


### Bug Fixes

* guard post-result cleanup deadlines ([#19179](https://github.com/vm0-ai/vm0/issues/19179)) ([e1d2779](https://github.com/vm0-ai/vm0/commit/e1d2779ab9b32e0d195e1d5bf4d3ae7745022b5d))

## [0.2.5](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.4...guest-contracts-v0.2.5) (2026-06-26)


### Documentation

* document guest contracts public api ([#19064](https://github.com/vm0-ai/vm0/issues/19064)) ([f3ba3d1](https://github.com/vm0-ai/vm0/commit/f3ba3d1dc215502eb38276246334d5260ac853ee))

## [0.2.4](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.3...guest-contracts-v0.2.4) (2026-06-25)


### Bug Fixes

* harden guest runtime private file writes ([#18797](https://github.com/vm0-ai/vm0/issues/18797)) ([f334139](https://github.com/vm0-ai/vm0/commit/f334139eec67ff4bb64d2a47c3028505bd068cdd))

## [0.2.3](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.2...guest-contracts-v0.2.3) (2026-06-22)


### Bug Fixes

* separate Claude post-result cleanup lifecycle ([#18524](https://github.com/vm0-ai/vm0/issues/18524)) ([6dcad82](https://github.com/vm0-ai/vm0/commit/6dcad82ea6241cc2197e577867ba8bee00e13525))


### Refactoring

* centralize codex thread id contract ([#18499](https://github.com/vm0-ai/vm0/issues/18499)) ([9cecc84](https://github.com/vm0-ai/vm0/commit/9cecc8421f4073ce32b6529fff89049779a7c13e))

## [0.2.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.1...guest-contracts-v0.2.2) (2026-06-19)


### Documentation

* document guest environment contract ([#18331](https://github.com/vm0-ai/vm0/issues/18331)) ([816b22f](https://github.com/vm0-ai/vm0/commit/816b22fe19ce042754266633c64b6e8d30824413))

## [0.2.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.2.0...guest-contracts-v0.2.1) (2026-06-17)


### Refactoring

* remove stale feature switches and dead code ([#18090](https://github.com/vm0-ai/vm0/issues/18090)) ([9406838](https://github.com/vm0-ai/vm0/commit/940683865a2256f83b2d92d36cf102e0fb06e131))

## [0.2.0](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.1.2...guest-contracts-v0.2.0) (2026-06-17)


### Features

* **runner:** add local submit env overrides ([#17930](https://github.com/vm0-ai/vm0/issues/17930)) ([5c2c63c](https://github.com/vm0-ai/vm0/commit/5c2c63cdde42a7951e3af80dad7c892cdeca4de9))

## [0.1.2](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.1.1...guest-contracts-v0.1.2) (2026-06-17)


### Bug Fixes

* **runner:** validate benchmark env keys before startup ([#17999](https://github.com/vm0-ai/vm0/issues/17999)) ([4e6b823](https://github.com/vm0-ai/vm0/commit/4e6b823eba479c95cc7dbc8e377621f99b7ea5bf))

## [0.1.1](https://github.com/vm0-ai/vm0/compare/guest-contracts-v0.1.0...guest-contracts-v0.1.1) (2026-06-15)


### Refactoring

* centralize guest env key names ([#17626](https://github.com/vm0-ai/vm0/issues/17626)) ([476546d](https://github.com/vm0-ai/vm0/commit/476546de9d385733c481558b422511b30b1cc45a))
