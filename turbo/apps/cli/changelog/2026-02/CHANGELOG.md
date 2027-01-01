# Changelog - 2026-02

[Current changelog](../../CHANGELOG.md)

## [9.38.5](https://github.com/vm0-ai/vm0/compare/cli-v9.38.4...cli-v9.38.5) (2026-02-28)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.20.0

## [9.38.4](https://github.com/vm0-ai/vm0/compare/cli-v9.38.3...cli-v9.38.4) (2026-02-23)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.19.0

## [9.38.3](https://github.com/vm0-ai/vm0/compare/cli-v9.38.2...cli-v9.38.3) (2026-02-22)


### Bug Fixes

* **api:** use framework-based filename lookup in instructions api ([#3192](https://github.com/vm0-ai/vm0/issues/3192)) ([607608a](https://github.com/vm0-ai/vm0/commit/607608aa76b4237e2692dec598318a614e44ac02))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.18.1

## [9.38.2](https://github.com/vm0-ai/vm0/compare/cli-v9.38.1...cli-v9.38.2) (2026-02-22)


### Bug Fixes

* **cli:** test release-please cli version bump ([#3179](https://github.com/vm0-ai/vm0/issues/3179)) ([8eb6b9e](https://github.com/vm0-ai/vm0/commit/8eb6b9e811ac438d2788181fc6f3e5c70890dd53))
* **runner:** add path validation and ci hash guards ([#3161](https://github.com/vm0-ai/vm0/issues/3161)) ([c5313ff](https://github.com/vm0-ai/vm0/commit/c5313ffdaee030c5fb3d48b950c8d7b6e36e90ae))

## [9.38.1](https://github.com/vm0-ai/vm0/compare/cli-v9.38.0...cli-v9.38.1) (2026-02-18)


### Bug Fixes

* **ci:** unique runner name per metal host ([#3141](https://github.com/vm0-ai/vm0/issues/3141)) ([ad5dcf4](https://github.com/vm0-ai/vm0/commit/ad5dcf49e603392ac476d2e44a033e635756d47b))
* **cli:** check dependencies before connecting computer connector ([#3146](https://github.com/vm0-ai/vm0/issues/3146)) ([1e9d814](https://github.com/vm0-ai/vm0/commit/1e9d814ea5b49fbe687bbab3e6b8357fbdbe7619))
* **e2e:** make agent names unique to prevent compose config collisions ([#3147](https://github.com/vm0-ai/vm0/issues/3147)) ([022c83f](https://github.com/vm0-ai/vm0/commit/022c83fcb4dd21135b50964d71f8cac193d42254))
* **e2e:** make secret and variable names unique in t20-schedule test ([#3149](https://github.com/vm0-ai/vm0/issues/3149)) ([4ef861f](https://github.com/vm0-ai/vm0/commit/4ef861f72b361bf9a66201f512e58a8d65a40261))

## [9.38.0](https://github.com/vm0-ai/vm0/compare/cli-v9.37.7...cli-v9.38.0) (2026-02-18)


### Features

* **cli:** add computer connector support ([#3124](https://github.com/vm0-ai/vm0/issues/3124)) ([a950821](https://github.com/vm0-ai/vm0/commit/a9508213014337b0a4a7effb4756ed7056e3cb0f))


### Performance Improvements

* **ci:** deploy runner to all metal hosts in parallel ([#3134](https://github.com/vm0-ai/vm0/issues/3134)) ([88152d3](https://github.com/vm0-ai/vm0/commit/88152d30f602490b463ce6049d327c67d21516cb))
* **ci:** increase runner e2e parallelism to 5 per host ([#3135](https://github.com/vm0-ai/vm0/issues/3135)) ([d81e066](https://github.com/vm0-ai/vm0/commit/d81e066c9b6b3520ba6a734b0b62bd2ddb030f5f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.18.0

## [9.37.7](https://github.com/vm0-ai/vm0/compare/cli-v9.37.6...cli-v9.37.7) (2026-02-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.17.0

## [9.37.6](https://github.com/vm0-ai/vm0/compare/cli-v9.37.5...cli-v9.37.6) (2026-02-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.16.1

## [9.37.5](https://github.com/vm0-ai/vm0/compare/cli-v9.37.4...cli-v9.37.5) (2026-02-16)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.16.0

## [9.37.4](https://github.com/vm0-ai/vm0/compare/cli-v9.37.3...cli-v9.37.4) (2026-02-15)


### Bug Fixes

* **cli:** use fake timers in usage tests to avoid time-dependent failures ([#3032](https://github.com/vm0-ai/vm0/issues/3032)) ([9cd34bf](https://github.com/vm0-ai/vm0/commit/9cd34bfe0a4b7d1ca3fe3f413fca2ab9d7edf6b5))

## [9.37.3](https://github.com/vm0-ai/vm0/compare/cli-v9.37.2...cli-v9.37.3) (2026-02-13)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.15.0

## [9.37.2](https://github.com/vm0-ai/vm0/compare/cli-v9.37.1...cli-v9.37.2) (2026-02-13)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.14.0

## [9.37.1](https://github.com/vm0-ai/vm0/compare/cli-v9.37.0...cli-v9.37.1) (2026-02-12)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.13.0

## [9.37.0](https://github.com/vm0-ai/vm0/compare/cli-v9.36.0...cli-v9.37.0) (2026-02-12)


### Features

* add notify-slack preference to gate slack schedule notifications ([#2945](https://github.com/vm0-ai/vm0/issues/2945)) ([a0058e6](https://github.com/vm0-ai/vm0/commit/a0058e6d2c2a7f6c4d20c78a287488ba843cce02))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.12.0

## [9.36.0](https://github.com/vm0-ai/vm0/compare/cli-v9.35.0...cli-v9.36.0) (2026-02-12)


### Features

* **email:** add email notifications and reply-to-continue via Resend ([#2836](https://github.com/vm0-ai/vm0/issues/2836)) ([fd6aa4c](https://github.com/vm0-ai/vm0/commit/fd6aa4c032a84f25e8c6a8cf4ba4cef5ff070bd9))
* **storage:** add optional volume support for graceful degradation ([#2929](https://github.com/vm0-ai/vm0/issues/2929)) ([fd052a4](https://github.com/vm0-ai/vm0/commit/fd052a4fef4b2157bb1b1a7a2a0eaccffa6ff262))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.11.0

## [9.35.0](https://github.com/vm0-ai/vm0/compare/cli-v9.34.0...cli-v9.35.0) (2026-02-12)


### Features

* allow users to set timezone preference for sandbox and scheduling ([#2866](https://github.com/vm0-ai/vm0/issues/2866)) ([89437c7](https://github.com/vm0-ai/vm0/commit/89437c733b4e34eee46009b20c99f455c5963289))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.10.0

## [9.34.0](https://github.com/vm0-ai/vm0/compare/cli-v9.33.0...cli-v9.34.0) (2026-02-11)


### Features

* **cli:** add auto-pagination to logs command ([#2855](https://github.com/vm0-ai/vm0/issues/2855)) ([e487a1a](https://github.com/vm0-ai/vm0/commit/e487a1a687146002f3d7abf2b4904b507b3b29c5))

## [9.33.0](https://github.com/vm0-ai/vm0/compare/cli-v9.32.0...cli-v9.33.0) (2026-02-10)


### Features

* **cli:** add agent delete command ([#2767](https://github.com/vm0-ai/vm0/issues/2767)) ([11d555a](https://github.com/vm0-ai/vm0/commit/11d555ad5432a9893ddc37e55f89a58e7dd5657c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.9.0

## [9.32.0](https://github.com/vm0-ai/vm0/compare/cli-v9.31.1...cli-v9.32.0) (2026-02-10)


### Features

* **cli:** add --check-env flag to vm0 run commands ([#2760](https://github.com/vm0-ai/vm0/issues/2760)) ([f6711e0](https://github.com/vm0-ai/vm0/commit/f6711e0d047aa872c76f97c8cfaf1257d2f35fb0))
* **slack:** send DM notification when scheduled agent run completes ([#2720](https://github.com/vm0-ai/vm0/issues/2720)) ([77cf47b](https://github.com/vm0-ai/vm0/commit/77cf47b9911a28394bd0b851d75183ea22764bab))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.8.0

## [9.31.1](https://github.com/vm0-ai/vm0/compare/cli-v9.31.0...cli-v9.31.1) (2026-02-10)


### Bug Fixes

* exclude connector-provided secrets from missing-secrets checks ([#2752](https://github.com/vm0-ai/vm0/issues/2752)) ([3dc98d4](https://github.com/vm0-ai/vm0/commit/3dc98d47451a2084b50a9a6ebce2f2ccb31d2833)), closes [#2747](https://github.com/vm0-ai/vm0/issues/2747)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.7.1

## [9.31.0](https://github.com/vm0-ai/vm0/compare/cli-v9.30.1...cli-v9.31.0) (2026-02-10)


### Features

* **platform:** add environment variables setup page ([#2737](https://github.com/vm0-ai/vm0/issues/2737)) ([d33842a](https://github.com/vm0-ai/vm0/commit/d33842a2e5e72eb5bfebe66cd442135b49f35a51))

## [9.30.1](https://github.com/vm0-ai/vm0/compare/cli-v9.30.0...cli-v9.30.1) (2026-02-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.7.0

## [9.30.0](https://github.com/vm0-ai/vm0/compare/cli-v9.29.5...cli-v9.30.0) (2026-02-10)


### Features

* **cli:** enable GitHub URL compose without experimental flag ([#2728](https://github.com/vm0-ai/vm0/issues/2728)) ([3158138](https://github.com/vm0-ai/vm0/commit/315813840b9590aca5d5f52575dcb24ddfebbae2)), closes [#2724](https://github.com/vm0-ai/vm0/issues/2724)

## [9.29.5](https://github.com/vm0-ai/vm0/compare/cli-v9.29.4...cli-v9.29.5) (2026-02-09)


### Bug Fixes

* **cli:** use nullish coalescing for sentry environment fallback ([#2709](https://github.com/vm0-ai/vm0/issues/2709)) ([b70248f](https://github.com/vm0-ai/vm0/commit/b70248fa7e0685091ddbbdd3de2f7a2747df23c8))

## [9.29.4](https://github.com/vm0-ai/vm0/compare/cli-v9.29.3...cli-v9.29.4) (2026-02-09)


### Bug Fixes

* **web:** disable json query to fix flaky ambiguous-prefix test ([#2701](https://github.com/vm0-ai/vm0/issues/2701)) ([a5f8e8a](https://github.com/vm0-ai/vm0/commit/a5f8e8a375a3a84c46518780201b66f75ea845a3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.6.1

## [9.29.3](https://github.com/vm0-ai/vm0/compare/cli-v9.29.2...cli-v9.29.3) (2026-02-09)


### Bug Fixes

* **cli:** add missing try/catch to auth and cook commands ([#2690](https://github.com/vm0-ai/vm0/issues/2690)) ([216758d](https://github.com/vm0-ai/vm0/commit/216758de8f0a860dde5c5b69df9ea15e0eddccb7))
* **cli:** add missing try/catch to onboard command ([#2699](https://github.com/vm0-ai/vm0/issues/2699)) ([cec0044](https://github.com/vm0-ai/vm0/commit/cec00445c45b0ce6ff2cc8a5e83191442b85d126))
* **test:** remove vi.unstubAllEnvs from CLI tests and fix compose job race condition ([#2695](https://github.com/vm0-ai/vm0/issues/2695)) ([04ab29b](https://github.com/vm0-ai/vm0/commit/04ab29bf89201bb921d6a2f63b9ea4e3f2ab899d))

## [9.29.2](https://github.com/vm0-ai/vm0/compare/cli-v9.29.1...cli-v9.29.2) (2026-02-09)


### Bug Fixes

* **cli:** add error handling to connector connect and display error.cause ([#2682](https://github.com/vm0-ai/vm0/issues/2682)) ([d19a29e](https://github.com/vm0-ai/vm0/commit/d19a29e5e2134de5fd7b28bb1ee16467cb6d7046))
* **cli:** map 403 forbidden to user-friendly message in auth flow ([#2673](https://github.com/vm0-ai/vm0/issues/2673)) ([959d79d](https://github.com/vm0-ai/vm0/commit/959d79d7a99c91e38a97756f5acccd5045905e1c))

## [9.29.1](https://github.com/vm0-ai/vm0/compare/cli-v9.29.0...cli-v9.29.1) (2026-02-09)


### Bug Fixes

* **cli:** display error.cause for fetch failures and fix onboard auth error handling ([#2669](https://github.com/vm0-ai/vm0/issues/2669)) ([658e998](https://github.com/vm0-ai/vm0/commit/658e9985705229cd8500f90c2183f1af8923cad9))

## [9.29.0](https://github.com/vm0-ai/vm0/compare/cli-v9.28.0...cli-v9.29.0) (2026-02-09)


### Features

* **cli:** add filtering options to run list command ([#2646](https://github.com/vm0-ai/vm0/issues/2646)) ([73c3509](https://github.com/vm0-ai/vm0/commit/73c3509380b5038eb5b97df6ab50106d41ea7358))


### Bug Fixes

* **cli:** add error handling to login command and fix sentry filter ([#2650](https://github.com/vm0-ai/vm0/issues/2650)) ([8145fab](https://github.com/vm0-ai/vm0/commit/8145fab77f22cec51dd8b69ec4508d33f440b42c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.6.0

## [9.28.0](https://github.com/vm0-ai/vm0/compare/cli-v9.27.2...cli-v9.28.0) (2026-02-09)


### Features

* **cli:** enhance vm0 info command with debug-focused output ([#2643](https://github.com/vm0-ai/vm0/issues/2643)) ([cc9ed3c](https://github.com/vm0-ai/vm0/commit/cc9ed3c25fb7f0cc18cadf37b7944fe2720f5808)), closes [#2639](https://github.com/vm0-ai/vm0/issues/2639)

## [9.27.2](https://github.com/vm0-ai/vm0/compare/cli-v9.27.1...cli-v9.27.2) (2026-02-09)


### Bug Fixes

* **cli:** add homebrew arm64 path detection for auto-upgrade ([#2648](https://github.com/vm0-ai/vm0/issues/2648)) ([870c74a](https://github.com/vm0-ai/vm0/commit/870c74ac3f8aae4cab08adbcea4dcc0c26ae0393)), closes [#2637](https://github.com/vm0-ai/vm0/issues/2637)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.5.1

## [9.27.1](https://github.com/vm0-ai/vm0/compare/cli-v9.27.0...cli-v9.27.1) (2026-02-09)


### Bug Fixes

* **cli:** remove client-side env validation from cook command ([#2626](https://github.com/vm0-ai/vm0/issues/2626)) ([7d8c4c8](https://github.com/vm0-ai/vm0/commit/7d8c4c890fe96e1ca38f08a7a4dbfa5687997224))

## [9.27.0](https://github.com/vm0-ai/vm0/compare/cli-v9.26.0...cli-v9.27.0) (2026-02-09)


### Features

* **cli:** add dashboard command with guided help ([#2574](https://github.com/vm0-ai/vm0/issues/2574)) ([4e1d37a](https://github.com/vm0-ai/vm0/commit/4e1d37ad35046bb8d4cfbcec3e7028415e2339e5))

## [9.26.0](https://github.com/vm0-ai/vm0/compare/cli-v9.25.0...cli-v9.26.0) (2026-02-09)


### Features

* **cli:** add --json flag and deprecate --porcelain ([#2613](https://github.com/vm0-ai/vm0/issues/2613)) ([f4fcdb1](https://github.com/vm0-ai/vm0/commit/f4fcdb19b1766386fc89fc69d0f82901fb06db26))
* **cli:** show connector-derived secret names in secret list ([#2602](https://github.com/vm0-ai/vm0/issues/2602)) ([877a318](https://github.com/vm0-ai/vm0/commit/877a31858cf10b7d3d6060d6e10e606c22cd2a83)), closes [#2601](https://github.com/vm0-ai/vm0/issues/2601)


### Bug Fixes

* **cli:** align error symbols, color semantics, and message formatting with design guideline ([#2615](https://github.com/vm0-ai/vm0/issues/2615)) ([1e70bc2](https://github.com/vm0-ai/vm0/commit/1e70bc23b917c9b8f5132b11029941030e17d4c1))
* **cli:** route error messages and hints to stderr across all commands ([#2614](https://github.com/vm0-ai/vm0/issues/2614)) ([4d7d406](https://github.com/vm0-ai/vm0/commit/4d7d406481f86ab39d17333b9ac550b943b6ea8f))
* **cli:** route error messages to stderr in init command ([#2612](https://github.com/vm0-ai/vm0/issues/2612)) ([93af64e](https://github.com/vm0-ai/vm0/commit/93af64efbe0c8b891e8387ec21089508c02adcf4))
* **cli:** route error messages to stderr per CLI design guideline ([#2609](https://github.com/vm0-ai/vm0/issues/2609)) ([a993299](https://github.com/vm0-ai/vm0/commit/a993299c2705bf945d7309cf5c42148c38cd1a29))
* **cli:** route run-failed output to stderr ([#2610](https://github.com/vm0-ai/vm0/issues/2610)) ([97e1081](https://github.com/vm0-ai/vm0/commit/97e1081e72c1b44501450c106e3bb6a94a6abd39))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.5.0

## [9.25.0](https://github.com/vm0-ai/vm0/compare/cli-v9.24.1...cli-v9.25.0) (2026-02-07)


### Features

* **cli:** add connector list and disconnect commands ([#2570](https://github.com/vm0-ai/vm0/issues/2570)) ([aec1120](https://github.com/vm0-ai/vm0/commit/aec1120600d0ab0709803f643038493ecc6f8bb9))
* **cli:** add connector status command for detailed connector view ([#2582](https://github.com/vm0-ai/vm0/issues/2582)) ([c342888](https://github.com/vm0-ai/vm0/commit/c342888a913edb0d7e382bc4b76b91e136decf6b)), closes [#2571](https://github.com/vm0-ai/vm0/issues/2571)


### Bug Fixes

* **cli:** remove session code display from connector connect ([#2569](https://github.com/vm0-ai/vm0/issues/2569)) ([2a8fae3](https://github.com/vm0-ai/vm0/commit/2a8fae30b90764d089140fde15cbf3df021c7563))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.4.2

## [9.24.1](https://github.com/vm0-ai/vm0/compare/cli-v9.24.0...cli-v9.24.1) (2026-02-07)


### Bug Fixes

* **schedule:** validate secrets/vars against platform tables ([#2558](https://github.com/vm0-ai/vm0/issues/2558)) ([f19d550](https://github.com/vm0-ai/vm0/commit/f19d5506e61f16536bf163e5884266d31326fe40))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.4.1

## [9.24.0](https://github.com/vm0-ai/vm0/compare/cli-v9.23.0...cli-v9.24.0) (2026-02-07)


### Features

* **connector:** implement github oauth connector with cli support ([#2446](https://github.com/vm0-ai/vm0/issues/2446)) ([c12c97a](https://github.com/vm0-ai/vm0/commit/c12c97a2af0b74d8bdfd452e2cbe7000f9e24f34))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.4.0

## [9.23.0](https://github.com/vm0-ai/vm0/compare/cli-v9.22.0...cli-v9.23.0) (2026-02-07)


### Features

* **web:** add server-side github compose api ([#2473](https://github.com/vm0-ai/vm0/issues/2473)) ([9ab1f23](https://github.com/vm0-ai/vm0/commit/9ab1f2344f11086fd0f4c30036d04c72fab61b68))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.3.0

## [9.22.0](https://github.com/vm0-ai/vm0/compare/cli-v9.21.0...cli-v9.22.0) (2026-02-06)


### Features

* **cli:** add --porcelain option to compose command ([#2494](https://github.com/vm0-ai/vm0/issues/2494)) ([f5f5a3f](https://github.com/vm0-ai/vm0/commit/f5f5a3fad10cff2a2cc7e962d40062f9c004fd88))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.2.2

## [9.21.0](https://github.com/vm0-ai/vm0/compare/cli-v9.20.2...cli-v9.21.0) (2026-02-06)


### Features

* **cli:** add interactive mode and --body flag for secret set command ([#2441](https://github.com/vm0-ai/vm0/issues/2441)) ([8d75b85](https://github.com/vm0-ai/vm0/commit/8d75b85bbe7a2c29b586ac832f040d4c073ee2ce))
* **cli:** integrate sentry for error monitoring ([#2416](https://github.com/vm0-ai/vm0/issues/2416)) ([d6b2937](https://github.com/vm0-ai/vm0/commit/d6b29374bd6842e6e531b11c207a231cb1bce539))


### Bug Fixes

* **cli:** map 401/403 responses to user-friendly error messages ([#2475](https://github.com/vm0-ai/vm0/issues/2475)) ([ed384fb](https://github.com/vm0-ai/vm0/commit/ed384fb109c32046335f789f42974261d8c05fec))
* **cli:** support repository root GitHub URLs in vm0 compose ([#2427](https://github.com/vm0-ai/vm0/issues/2427)) ([6c0ba38](https://github.com/vm0-ai/vm0/commit/6c0ba385bdca8a63d1bff03840d0595150d78cd4)), closes [#2423](https://github.com/vm0-ai/vm0/issues/2423)
* **core:** handle trailing slashes in GitHub URL parsing ([#2459](https://github.com/vm0-ai/vm0/issues/2459)) ([10226c7](https://github.com/vm0-ai/vm0/commit/10226c74372cfd3a9e9f08295ad086c41e80acc7)), closes [#2455](https://github.com/vm0-ai/vm0/issues/2455)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.2.1

## [9.20.2](https://github.com/vm0-ai/vm0/compare/cli-v9.20.1...cli-v9.20.2) (2026-02-05)


### Bug Fixes

* **dev:** change pre-commit hooks to serial execution ([#2422](https://github.com/vm0-ai/vm0/issues/2422)) ([2505c13](https://github.com/vm0-ai/vm0/commit/2505c13d11bb38376b3e6343a051a7814b011a61))

## [9.20.1](https://github.com/vm0-ai/vm0/compare/cli-v9.20.0...cli-v9.20.1) (2026-02-05)


### Bug Fixes

* **cli:** normalize agent name to lowercase before uploading instructions ([#2417](https://github.com/vm0-ai/vm0/issues/2417)) ([afb1a9c](https://github.com/vm0-ai/vm0/commit/afb1a9cb07fe2aeef4b139ff79a1179351ff35c8)), closes [#2414](https://github.com/vm0-ai/vm0/issues/2414)

## [9.20.0](https://github.com/vm0-ai/vm0/compare/cli-v9.19.0...cli-v9.20.0) (2026-02-05)


### Features

* **cli:** mark agent sharing as experimental with safety flag ([#2393](https://github.com/vm0-ai/vm0/issues/2393)) ([0fe6188](https://github.com/vm0-ai/vm0/commit/0fe6188e8420a504a5afa4ce6794e3e769e9f63a))
* **cli:** support github url for vm0 compose command ([#2402](https://github.com/vm0-ai/vm0/issues/2402)) ([4df7b65](https://github.com/vm0-ai/vm0/commit/4df7b65f5cef16be99693213ad59c3bc91252f27))

## [9.19.0](https://github.com/vm0-ai/vm0/compare/cli-v9.18.0...cli-v9.19.0) (2026-02-05)


### Features

* **agent:** add agent sharing with acl-based access control ([#2377](https://github.com/vm0-ai/vm0/issues/2377)) ([d3f63c6](https://github.com/vm0-ai/vm0/commit/d3f63c61b08a93bf9cbffda51ff77f389e18316b))

## [9.18.0](https://github.com/vm0-ai/vm0/compare/cli-v9.17.2...cli-v9.18.0) (2026-02-04)


### Features

* **cli:** add vm0 variable command for server-side variable storage ([#2344](https://github.com/vm0-ai/vm0/issues/2344)) ([6831866](https://github.com/vm0-ai/vm0/commit/6831866c271e5b711fa979c1deef56c1ab9bd2a4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.2.0

## [9.17.2](https://github.com/vm0-ai/vm0/compare/cli-v9.17.1...cli-v9.17.2) (2026-02-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.1.0

## [9.17.1](https://github.com/vm0-ai/vm0/compare/cli-v9.17.0...cli-v9.17.1) (2026-02-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 8.0.0

## [9.17.0](https://github.com/vm0-ai/vm0/compare/cli-v9.16.0...cli-v9.17.0) (2026-02-04)


### Features

* **cli:** default to vm0.yaml when compose is called without arguments ([#2292](https://github.com/vm0-ai/vm0/issues/2292)) ([f928631](https://github.com/vm0-ai/vm0/commit/f9286315b25fc7265564b9b6a8819666e8c9790c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.15.0

## [9.16.0](https://github.com/vm0-ai/vm0/compare/cli-v9.15.2...cli-v9.16.0) (2026-02-04)


### Features

* **model-provider:** add deepseek api key support and simplify provider labels ([#2276](https://github.com/vm0-ai/vm0/issues/2276)) ([1fcd190](https://github.com/vm0-ai/vm0/commit/1fcd190fe8d95dc141001f911442b8f2b592c7d0)), closes [#2262](https://github.com/vm0-ai/vm0/issues/2262)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.14.0

## [9.15.2](https://github.com/vm0-ai/vm0/compare/cli-v9.15.1...cli-v9.15.2) (2026-02-04)


### Bug Fixes

* **cli:** remove shell option from claude command spawn ([#2273](https://github.com/vm0-ai/vm0/issues/2273)) ([b462f41](https://github.com/vm0-ai/vm0/commit/b462f418b97d6caf9ee63914d568975632eda134))

## [9.15.1](https://github.com/vm0-ai/vm0/compare/cli-v9.15.0...cli-v9.15.1) (2026-02-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.13.0

## [9.15.0](https://github.com/vm0-ai/vm0/compare/cli-v9.14.1...cli-v9.15.0) (2026-02-03)


### Features

* **model-provider:** add aws bedrock support with multi-auth provider architecture ([#2214](https://github.com/vm0-ai/vm0/issues/2214)) ([8009acf](https://github.com/vm0-ai/vm0/commit/8009acf84785e70aaf63f47e23358184d6058c22))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.12.0

## [9.14.1](https://github.com/vm0-ai/vm0/compare/cli-v9.14.0...cli-v9.14.1) (2026-02-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.11.0

## [9.14.0](https://github.com/vm0-ai/vm0/compare/cli-v9.13.1...cli-v9.14.0) (2026-02-03)


### Features

* **cli:** add agent clone command to download compose configuration ([#2209](https://github.com/vm0-ai/vm0/issues/2209)) ([14da2a5](https://github.com/vm0-ai/vm0/commit/14da2a57097a41ceb87724625033f4f18289fc8f))
* **cli:** add prompt to set model provider as default after setup ([#2203](https://github.com/vm0-ai/vm0/issues/2203)) ([87d260f](https://github.com/vm0-ai/vm0/commit/87d260fcae6389a4ddfffb3c391eeb5bce52990b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.10.0

## [9.13.1](https://github.com/vm0-ai/vm0/compare/cli-v9.13.0...cli-v9.13.1) (2026-02-03)


### Bug Fixes

* **cli:** add auto option in onboard model selection for openrouter ([#2189](https://github.com/vm0-ai/vm0/issues/2189)) ([c783333](https://github.com/vm0-ai/vm0/commit/c783333ff063b79aa3b62a577b46daf7326f5068))

## [9.13.0](https://github.com/vm0-ai/vm0/compare/cli-v9.12.0...cli-v9.13.0) (2026-02-03)


### Features

* **cli:** improve model-provider setup ux with configuration status ([#2182](https://github.com/vm0-ai/vm0/issues/2182)) ([6c6617d](https://github.com/vm0-ai/vm0/commit/6c6617d5014ae86861df99488e64b577ee94ef26))
* **core:** add openrouter-api-key model provider with auto routing ([#2151](https://github.com/vm0-ai/vm0/issues/2151)) ([861d7dc](https://github.com/vm0-ai/vm0/commit/861d7dcee779d4d0082e3b9f7deed67e1d429c02))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.9.0

## [9.12.0](https://github.com/vm0-ai/vm0/compare/cli-v9.11.0...cli-v9.12.0) (2026-02-02)


### Features

* **cli:** add silent auto-upgrade for compose and run commands ([#2120](https://github.com/vm0-ai/vm0/issues/2120)) ([891a7c4](https://github.com/vm0-ai/vm0/commit/891a7c4aa3f231af67ad5a6cbe8065ff481e6b87))

## [9.11.0](https://github.com/vm0-ai/vm0/compare/cli-v9.10.0...cli-v9.11.0) (2026-02-02)


### Features

* add moonshot-api-key provider with credential mapping and model selection ([#2110](https://github.com/vm0-ai/vm0/issues/2110)) ([88f8f9d](https://github.com/vm0-ai/vm0/commit/88f8f9d369529752eac68eec426153d8b82ab5fc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.8.0

## [9.10.0](https://github.com/vm0-ai/vm0/compare/cli-v9.9.2...cli-v9.10.0) (2026-02-02)


### Features

* **cli:** update marketplace when setup-claude runs on existing install ([#2117](https://github.com/vm0-ai/vm0/issues/2117)) ([a1c1810](https://github.com/vm0-ai/vm0/commit/a1c1810fc4edf214f00e1704d6aa969510bf4856)), closes [#2113](https://github.com/vm0-ai/vm0/issues/2113)


### Bug Fixes

* **cli:** show helpful hints when concurrent run limit is reached ([#2122](https://github.com/vm0-ai/vm0/issues/2122)) ([47c7dfa](https://github.com/vm0-ai/vm0/commit/47c7dfa4996ea615b0e14b0a22fd909774ccde87))

## [9.9.2](https://github.com/vm0-ai/vm0/compare/cli-v9.9.1...cli-v9.9.2) (2026-02-02)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.7.0

## [9.9.1](https://github.com/vm0-ai/vm0/compare/cli-v9.9.0...cli-v9.9.1) (2026-02-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.6.1

## [9.9.0](https://github.com/vm0-ai/vm0/compare/cli-v9.8.0...cli-v9.9.0) (2026-02-01)


### Features

* **cli:** release onboard banner update ([#2084](https://github.com/vm0-ai/vm0/issues/2084)) ([402820c](https://github.com/vm0-ai/vm0/commit/402820cbeabed134c3a757d4c8400037fce4c427))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.6.0
