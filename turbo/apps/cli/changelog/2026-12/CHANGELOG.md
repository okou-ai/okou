# Changelog - 2026-12

[Current changelog](../../CHANGELOG.md)

## [11.81.1](https://github.com/okou-ai/okou/compare/cli-v11.81.0...cli-v11.81.1) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.1
    * @okouai/connectors bumped to 3.43.0
    * @okouai/core bumped to 8.1083.0
    * @okouai/pi-agent-runtime bumped to 1.59.129

## [11.81.0](https://github.com/okou-ai/okou/compare/cli-v11.80.1...cli-v11.81.0) (2026-12-31)


### Features

* connect active sandboxes for files, commands and loopback ports ([#61900](https://github.com/okou-ai/okou/issues/61900)) ([0ecd0d5](https://github.com/okou-ai/okou/commit/0ecd0d5f22663dc78edcaf688bbeb4afef0407c0))
* manage local agents directly through herdr core ([#61881](https://github.com/okou-ai/okou/issues/61881)) ([08c3b6e](https://github.com/okou-ai/okou/commit/08c3b6e21aea0f4ba450cf374f91d7e94dbb0e71))


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.0
    * @okouai/core bumped to 8.1082.0
    * @okouai/pi-agent-runtime bumped to 1.59.128

## [11.80.1](https://github.com/okou-ai/okou/compare/cli-v11.80.0...cli-v11.80.1) (2026-12-31)


### Bug Fixes

* clarify chat approval status and connector permissions across clients ([#61871](https://github.com/okou-ai/okou/issues/61871)) ([f60ccbf](https://github.com/okou-ai/okou/commit/f60ccbf1090771d357804a9c5a07c4094693f65c))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.3.0
    * @okouai/core bumped to 8.1081.0
    * @okouai/pi-agent-runtime bumped to 1.59.127

## [11.80.0](https://github.com/okou-ai/okou/compare/cli-v11.79.0...cli-v11.80.0) (2026-12-31)


### Features

* review batch drive uploads in a chat card ([#61759](https://github.com/okou-ai/okou/issues/61759)) ([ab2eb95](https://github.com/okou-ai/okou/commit/ab2eb958d5c7852b996990d5468f13384c4910d2))


### Refactoring

* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.2.0
    * @okouai/core bumped to 8.1080.0
    * @okouai/pi-agent-runtime bumped to 1.59.126

## [11.79.0](https://github.com/okou-ai/okou/compare/cli-v11.78.5...cli-v11.79.0) (2026-12-31)


### Features

* review google workspace actions missing from official mcp tools ([#61810](https://github.com/okou-ai/okou/issues/61810)) ([4ab3a19](https://github.com/okou-ai/okou/commit/4ab3a19c0f374afcddc3c5a9f2825731c662e4ac))


### Bug Fixes

* close the retired device approval path and remove stale approval clients ([#61795](https://github.com/okou-ai/okou/issues/61795)) ([32ca78b](https://github.com/okou-ai/okou/commit/32ca78b87265bb639538d14666381d52c758339c))


### Performance Improvements

* stream drive mcp uploads and raise the agent limit to 8 mib ([#61745](https://github.com/okou-ai/okou/issues/61745)) ([2804ed3](https://github.com/okou-ai/okou/commit/2804ed341961af6feea38b01e0404f697997f473))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.1.0
    * @okouai/core bumped to 8.1079.2
    * @okouai/pi-agent-runtime bumped to 1.59.125

## [11.78.5](https://github.com/okou-ai/okou/compare/cli-v11.78.4...cli-v11.78.5) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.0.0
    * @okouai/core bumped to 8.1079.1
    * @okouai/pi-agent-runtime bumped to 1.59.124

## [11.78.4](https://github.com/okou-ai/okou/compare/cli-v11.78.3...cli-v11.78.4) (2026-12-31)


### Bug Fixes

* show verified approval scope and decision receipts across chat clients ([#61772](https://github.com/okou-ai/okou/issues/61772)) ([42acb04](https://github.com/okou-ai/okou/commit/42acb0434cc15fb177bab3254b8b29422fae1859))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.138.2
    * @okouai/core bumped to 8.1079.0
    * @okouai/pi-agent-runtime bumped to 1.59.123

## [11.78.3](https://github.com/okou-ai/okou/compare/cli-v11.78.2...cli-v11.78.3) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.138.1
    * @okouai/core bumped to 8.1078.1
    * @okouai/pi-agent-runtime bumped to 1.59.122

## [11.78.2](https://github.com/okou-ai/okou/compare/cli-v11.78.1...cli-v11.78.2) (2026-12-31)


### Refactoring

* retire legacy approval flows in favor of chat actions ([#61628](https://github.com/okou-ai/okou/issues/61628)) ([482cb96](https://github.com/okou-ai/okou/commit/482cb967bcc5e6df3d4bd22bfeffc509d0551153))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.138.0
    * @okouai/connectors bumped to 3.42.0
    * @okouai/core bumped to 8.1078.0
    * @okouai/pi-agent-runtime bumped to 1.59.121

## [11.78.1](https://github.com/okou-ai/okou/compare/cli-v11.78.0...cli-v11.78.1) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1077.0
    * @okouai/pi-agent-runtime bumped to 1.59.120

## [11.78.0](https://github.com/okou-ai/okou/compare/cli-v11.77.3...cli-v11.78.0) (2026-12-31)


### Features

* gate google calendar and contacts agent access on official mcp ([#61735](https://github.com/okou-ai/okou/issues/61735)) ([8aeabe1](https://github.com/okou-ai/okou/commit/8aeabe122e82aa32ebbd5dc917229cc155d0ba63))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.137.0
    * @okouai/connectors bumped to 3.41.0
    * @okouai/core bumped to 8.1076.0
    * @okouai/pi-agent-runtime bumped to 1.59.119

## [11.77.3](https://github.com/okou-ai/okou/compare/cli-v11.77.2...cli-v11.77.3) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.136.0
    * @okouai/core bumped to 8.1075.0
    * @okouai/pi-agent-runtime bumped to 1.59.118

## [11.77.2](https://github.com/okou-ai/okou/compare/cli-v11.77.1...cli-v11.77.2) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.135.0
    * @okouai/core bumped to 8.1074.1
    * @okouai/pi-agent-runtime bumped to 1.59.117

## [11.77.1](https://github.com/okou-ai/okou/compare/cli-v11.77.0...cli-v11.77.1) (2026-12-31)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.134.1
    * @okouai/core bumped to 8.1074.0
    * @okouai/pi-agent-runtime bumped to 1.59.116

## [11.77.0](https://github.com/okou-ai/okou/compare/cli-v11.76.0...cli-v11.77.0) (2026-12-31)


### Features

* group approval details and submit approvals inline across clients ([#61666](https://github.com/okou-ai/okou/issues/61666)) ([eded9de](https://github.com/okou-ai/okou/commit/eded9de5d29251b107090e995306eaff4792d149))


### Bug Fixes

* **cli:** put slide design guidance in presentation help ([#61444](https://github.com/okou-ai/okou/issues/61444)) ([6cd91e9](https://github.com/okou-ai/okou/commit/6cd91e99346fce461a03d4d61609c72142ce6ad8))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.134.0
    * @okouai/core bumped to 8.1073.0
    * @okouai/pi-agent-runtime bumped to 1.59.115

## [11.76.0](https://github.com/okou-ai/okou/compare/cli-v11.75.1...cli-v11.76.0) (2026-12-31)


### Features

* **browser:** make grouped cloud browser inputs available to everyone ([#61632](https://github.com/okou-ai/okou/issues/61632)) ([466bdb8](https://github.com/okou-ai/okou/commit/466bdb8ca94b7f6ee29c144a91b71f41e2086df2))


### Bug Fixes

* **deps:** update ws and patch glob for sentry ([#61635](https://github.com/okou-ai/okou/issues/61635)) ([dd839ce](https://github.com/okou-ai/okou/commit/dd839ce134971be170c0dc0ceedf76119371afe1))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.133.0
    * @okouai/connectors bumped to 3.40.1
    * @okouai/core bumped to 8.1072.0
    * @okouai/pi-agent-runtime bumped to 1.59.114

## [11.75.1](https://github.com/okou-ai/okou/compare/cli-v11.75.0...cli-v11.75.1) (2026-12-31)


### Refactoring

* remove standalone remote agent sessions ([#61584](https://github.com/okou-ai/okou/issues/61584)) ([7cdf5a3](https://github.com/okou-ai/okou/commit/7cdf5a33ebe1fa1195d49e2bab49bda6c631cf44))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.132.1
    * @okouai/core bumped to 8.1071.1
    * @okouai/pi-agent-runtime bumped to 1.59.113

## [11.75.0](https://github.com/okou-ai/okou/compare/cli-v11.74.0...cli-v11.75.0) (2026-12-30)


### Features

* unify chat approval requests across clients ([#61503](https://github.com/okou-ai/okou/issues/61503)) ([f296456](https://github.com/okou-ai/okou/commit/f296456cdace080f9b03033093639b647bd74c79))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.132.0
    * @okouai/core bumped to 8.1071.0
    * @okouai/pi-agent-runtime bumped to 1.59.112

## [11.74.0](https://github.com/okou-ai/okou/compare/cli-v11.73.0...cli-v11.74.0) (2026-12-30)


### Features

* **cli:** accept skill commands before updating agent instructions ([#61558](https://github.com/okou-ai/okou/issues/61558)) ([a55f6ed](https://github.com/okou-ai/okou/commit/a55f6ed4d739780fd98e648b2bc13c89e01f6828))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1070.1
    * @okouai/pi-agent-runtime bumped to 1.59.111

## [11.73.0](https://github.com/okou-ai/okou/compare/cli-v11.72.3...cli-v11.73.0) (2026-12-30)


### Features

* **browser:** fill multiple single-character inputs from one field ([#61500](https://github.com/okou-ai/okou/issues/61500)) ([ea4bfc6](https://github.com/okou-ai/okou/commit/ea4bfc6bf55d34036bbb80f1aa661384fe062a9f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.131.0
    * @okouai/core bumped to 8.1070.0
    * @okouai/pi-agent-runtime bumped to 1.59.110

## [11.72.3](https://github.com/okou-ai/okou/compare/cli-v11.72.2...cli-v11.72.3) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.130.0
    * @okouai/core bumped to 8.1069.0
    * @okouai/pi-agent-runtime bumped to 1.59.109

## [11.72.2](https://github.com/okou-ai/okou/compare/cli-v11.72.1...cli-v11.72.2) (2026-12-30)


### Bug Fixes

* **cli:** use Skill terminology when workflowAsSkills is enabled ([#61506](https://github.com/okou-ai/okou/issues/61506)) ([5d1ad4f](https://github.com/okou-ai/okou/commit/5d1ad4f940551395fa66de2ac1771fa5e93fe9e3))

## [11.72.1](https://github.com/okou-ai/okou/compare/cli-v11.72.0...cli-v11.72.1) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1068.1
    * @okouai/pi-agent-runtime bumped to 1.59.108

## [11.72.0](https://github.com/okou-ai/okou/compare/cli-v11.71.15...cli-v11.72.0) (2026-12-30)


### Features

* **image:** replace qwen image 3 with qwen image 3.5 on fal ([#61445](https://github.com/okou-ai/okou/issues/61445)) ([450bdcc](https://github.com/okou-ai/okou/commit/450bdccfc660841f4a4b2be0884b4c9047a9ef7e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.129.0
    * @okouai/core bumped to 8.1068.0
    * @okouai/pi-agent-runtime bumped to 1.59.107

## [11.71.15](https://github.com/okou-ai/okou/compare/cli-v11.71.14...cli-v11.71.15) (2026-12-30)


### Bug Fixes

* **browser:** continue chrome forms after a manual choice ([#61463](https://github.com/okou-ai/okou/issues/61463)) ([a64420d](https://github.com/okou-ai/okou/commit/a64420d0d4ad60cedf95a38a1fefb8f2db13f2ce))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.128.0
    * @okouai/core bumped to 8.1067.0
    * @okouai/pi-agent-runtime bumped to 1.59.106

## [11.71.14](https://github.com/okou-ai/okou/compare/cli-v11.71.13...cli-v11.71.14) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1066.0
    * @okouai/pi-agent-runtime bumped to 1.59.105

## [11.71.13](https://github.com/okou-ai/okou/compare/cli-v11.71.12...cli-v11.71.13) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.127.0
    * @okouai/core bumped to 8.1065.0
    * @okouai/pi-agent-runtime bumped to 1.59.104

## [11.71.12](https://github.com/okou-ai/okou/compare/cli-v11.71.11...cli-v11.71.12) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.126.0
    * @okouai/core bumped to 8.1064.1
    * @okouai/pi-agent-runtime bumped to 1.59.103

## [11.71.11](https://github.com/okou-ai/okou/compare/cli-v11.71.10...cli-v11.71.11) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1064.0
    * @okouai/pi-agent-runtime bumped to 1.59.102

## [11.71.10](https://github.com/okou-ai/okou/compare/cli-v11.71.9...cli-v11.71.10) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.125.2
    * @okouai/core bumped to 8.1063.0
    * @okouai/pi-agent-runtime bumped to 1.59.101

## [11.71.9](https://github.com/okou-ai/okou/compare/cli-v11.71.8...cli-v11.71.9) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.125.1
    * @okouai/core bumped to 8.1062.2
    * @okouai/pi-agent-runtime bumped to 1.59.100

## [11.71.8](https://github.com/okou-ai/okou/compare/cli-v11.71.7...cli-v11.71.8) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.125.0
    * @okouai/core bumped to 8.1062.1
    * @okouai/pi-agent-runtime bumped to 1.59.99

## [11.71.7](https://github.com/okou-ai/okou/compare/cli-v11.71.6...cli-v11.71.7) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1062.0
    * @okouai/pi-agent-runtime bumped to 1.59.98

## [11.71.6](https://github.com/okou-ai/okou/compare/cli-v11.71.5...cli-v11.71.6) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1061.0
    * @okouai/pi-agent-runtime bumped to 1.59.97

## [11.71.5](https://github.com/okou-ai/okou/compare/cli-v11.71.4...cli-v11.71.5) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.124.0
    * @okouai/core bumped to 8.1060.0
    * @okouai/pi-agent-runtime bumped to 1.59.96

## [11.71.4](https://github.com/okou-ai/okou/compare/cli-v11.71.3...cli-v11.71.4) (2026-12-29)


### Bug Fixes

* **cli:** isolate bulk transfers from interactive commands and ticket renewal ([#61196](https://github.com/okou-ai/okou/issues/61196)) ([a095bfd](https://github.com/okou-ai/okou/commit/a095bfdd423dfd5fc4f18392f537295f1e0daa11))

## [11.71.3](https://github.com/okou-ai/okou/compare/cli-v11.71.2...cli-v11.71.3) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.123.0
    * @okouai/connectors bumped to 3.40.0
    * @okouai/core bumped to 8.1059.0
    * @okouai/pi-agent-runtime bumped to 1.59.95

## [11.71.2](https://github.com/okou-ai/okou/compare/cli-v11.71.1...cli-v11.71.2) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.122.0
    * @okouai/core bumped to 8.1058.0
    * @okouai/pi-agent-runtime bumped to 1.59.94

## [11.71.1](https://github.com/okou-ai/okou/compare/cli-v11.71.0...cli-v11.71.1) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.121.1
    * @okouai/core bumped to 8.1057.1
    * @okouai/pi-agent-runtime bumped to 1.59.93

## [11.71.0](https://github.com/okou-ai/okou/compare/cli-v11.70.4...cli-v11.71.0) (2026-12-29)


### Features

* connect messaging integrations from chat and resume the task ([#60833](https://github.com/okou-ai/okou/issues/60833)) ([80a755c](https://github.com/okou-ai/okou/commit/80a755cb1485bf0af1d502fe17f8865caf23d8fe))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.121.0
    * @okouai/core bumped to 8.1057.0
    * @okouai/pi-agent-runtime bumped to 1.59.92

## [11.70.4](https://github.com/okou-ai/okou/compare/cli-v11.70.3...cli-v11.70.4) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1056.0
    * @okouai/pi-agent-runtime bumped to 1.59.91

## [11.70.3](https://github.com/okou-ai/okou/compare/cli-v11.70.2...cli-v11.70.3) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.120.0
    * @okouai/core bumped to 8.1055.0
    * @okouai/pi-agent-runtime bumped to 1.59.90

## [11.70.2](https://github.com/okou-ai/okou/compare/cli-v11.70.1...cli-v11.70.2) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1054.0
    * @okouai/pi-agent-runtime bumped to 1.59.89

## [11.70.1](https://github.com/okou-ai/okou/compare/cli-v11.70.0...cli-v11.70.1) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.119.3
    * @okouai/core bumped to 8.1053.1
    * @okouai/pi-agent-runtime bumped to 1.59.88

## [11.70.0](https://github.com/okou-ai/okou/compare/cli-v11.69.3...cli-v11.70.0) (2026-12-29)


### Features

* **okou-node:** batch directory transfers and compare svc:fs with rsync in the cli ([#60753](https://github.com/okou-ai/okou/issues/60753)) ([5646080](https://github.com/okou-ai/okou/commit/564608099ea4f065df612d1dec0bab806f509b5d))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1053.0
    * @okouai/pi-agent-runtime bumped to 1.59.87

## [11.69.3](https://github.com/okou-ai/okou/compare/cli-v11.69.2...cli-v11.69.3) (2026-12-29)


### Bug Fixes

* separate drive mcp file actions from member oauth ([#60689](https://github.com/okou-ai/okou/issues/60689)) ([bbdab9f](https://github.com/okou-ai/okou/commit/bbdab9f5b30ebc12748d33c4359167f9c7735d2a))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.119.2
    * @okouai/core bumped to 8.1052.0
    * @okouai/pi-agent-runtime bumped to 1.59.86

## [11.69.2](https://github.com/okou-ai/okou/compare/cli-v11.69.1...cli-v11.69.2) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.119.1
    * @okouai/core bumped to 8.1051.1
    * @okouai/pi-agent-runtime bumped to 1.59.85

## [11.69.1](https://github.com/okou-ai/okou/compare/cli-v11.69.0...cli-v11.69.1) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1051.0
    * @okouai/pi-agent-runtime bumped to 1.59.84

## [11.69.0](https://github.com/okou-ai/okou/compare/cli-v11.68.0...cli-v11.69.0) (2026-12-28)


### Features

* decouple remote agent access from chat runs ([#60703](https://github.com/okou-ai/okou/issues/60703)) ([f033bb2](https://github.com/okou-ai/okou/commit/f033bb2904aac3c4b4a8a3da3acb551dbbe102cd))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.119.0
    * @okouai/core bumped to 8.1050.0
    * @okouai/pi-agent-runtime bumped to 1.59.83

## [11.68.0](https://github.com/okou-ai/okou/compare/cli-v11.67.0...cli-v11.68.0) (2026-12-28)


### Features

* **connectors:** switch drive and slides agent access independently ([#60530](https://github.com/okou-ai/okou/issues/60530)) ([6a9a15d](https://github.com/okou-ai/okou/commit/6a9a15d02c7b30d5681564f8b7054fcf4fc62369))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.118.0
    * @okouai/core bumped to 8.1049.1
    * @okouai/pi-agent-runtime bumped to 1.59.82

## [11.67.0](https://github.com/okou-ai/okou/compare/cli-v11.66.2...cli-v11.67.0) (2026-12-28)


### Features

* **connectors:** isolate drive and slides rollouts and unify gmail access ([#60518](https://github.com/okou-ai/okou/issues/60518)) ([72c9d23](https://github.com/okou-ai/okou/commit/72c9d23481fb71cbb3b9308486483fea1ba70080))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.117.0
    * @okouai/connectors bumped to 3.39.0
    * @okouai/core bumped to 8.1049.0
    * @okouai/pi-agent-runtime bumped to 1.59.81

## [11.66.2](https://github.com/okou-ai/okou/compare/cli-v11.66.1...cli-v11.66.2) (2026-12-28)


### Bug Fixes

* **cli:** preserve stroked text on svg paths in pptx exports ([#60596](https://github.com/okou-ai/okou/issues/60596)) ([b73a5fb](https://github.com/okou-ai/okou/commit/b73a5fbf4e3957e513ce1de163ecf99fd922ed9b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.116.1
    * @okouai/core bumped to 8.1048.0
    * @okouai/pi-agent-runtime bumped to 1.59.80

## [11.66.1](https://github.com/okou-ai/okou/compare/cli-v11.66.0...cli-v11.66.1) (2026-12-28)


### Bug Fixes

* **mail:** expose batch-send in cli help and web prompts ([#60533](https://github.com/okou-ai/okou/issues/60533)) ([16e7cf8](https://github.com/okou-ai/okou/commit/16e7cf8378287719d557c449c59a31f7c7352694))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1047.1
    * @okouai/pi-agent-runtime bumped to 1.59.79

## [11.66.0](https://github.com/okou-ai/okou/compare/cli-v11.65.2...cli-v11.66.0) (2026-12-28)


### Features

* **presentation:** lock html-only built-in templates to web slides and verify pptx conversion ([#60543](https://github.com/okou-ai/okou/issues/60543)) ([b6b923f](https://github.com/okou-ai/okou/commit/b6b923fadb97823c87702dc8d25ea59cbcb4f0eb))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.116.0
    * @okouai/core bumped to 8.1047.0
    * @okouai/pi-agent-runtime bumped to 1.59.78

## [11.65.2](https://github.com/okou-ai/okou/compare/cli-v11.65.1...cli-v11.65.2) (2026-12-28)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.115.0
    * @okouai/core bumped to 8.1046.0
    * @okouai/pi-agent-runtime bumped to 1.59.77

## [11.65.1](https://github.com/okou-ai/okou/compare/cli-v11.65.0...cli-v11.65.1) (2026-12-28)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.114.2
    * @okouai/core bumped to 8.1045.0
    * @okouai/pi-agent-runtime bumped to 1.59.76

## [11.65.0](https://github.com/okou-ai/okou/compare/cli-v11.64.8...cli-v11.65.0) (2026-12-28)


### Features

* **preview:** use the shared api gateway for pull requests and staging ([#60395](https://github.com/okou-ai/okou/issues/60395)) ([561fd48](https://github.com/okou-ai/okou/commit/561fd4824d95173e72d2218f9da847bf3f84b985))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.114.1
    * @okouai/connectors bumped to 3.38.4
    * @okouai/core bumped to 8.1044.0
    * @okouai/pi-agent-runtime bumped to 1.59.75

## [11.64.8](https://github.com/okou-ai/okou/compare/cli-v11.64.7...cli-v11.64.8) (2026-12-28)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1043.0
    * @okouai/pi-agent-runtime bumped to 1.59.74

## [11.64.7](https://github.com/okou-ai/okou/compare/cli-v11.64.6...cli-v11.64.7) (2026-12-28)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.114.0
    * @okouai/core bumped to 8.1042.0
    * @okouai/pi-agent-runtime bumped to 1.59.73

## [11.64.6](https://github.com/okou-ai/okou/compare/cli-v11.64.5...cli-v11.64.6) (2026-12-27)


### Bug Fixes

* **connectors:** finish oauth in the originating browser or app ([#60311](https://github.com/okou-ai/okou/issues/60311)) ([0ad2f66](https://github.com/okou-ai/okou/commit/0ad2f6680222a2503a8936e14724eb17749ba383))
* isolate hosted site delivery for each preview environment ([#60328](https://github.com/okou-ai/okou/issues/60328)) ([54dcc83](https://github.com/okou-ai/okou/commit/54dcc836b21e60fbf78228278e47167b4072ddd0))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.113.0
    * @okouai/connectors bumped to 3.38.3
    * @okouai/core bumped to 8.1041.1
    * @okouai/pi-agent-runtime bumped to 1.59.72

## [11.64.5](https://github.com/okou-ai/okou/compare/cli-v11.64.4...cli-v11.64.5) (2026-12-27)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1041.0
    * @okouai/pi-agent-runtime bumped to 1.59.71

## [11.64.4](https://github.com/okou-ai/okou/compare/cli-v11.64.3...cli-v11.64.4) (2026-12-27)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.112.0
    * @okouai/core bumped to 8.1040.0
    * @okouai/pi-agent-runtime bumped to 1.59.70

## [11.64.3](https://github.com/okou-ai/okou/compare/cli-v11.64.2...cli-v11.64.3) (2026-12-26)


### Refactoring

* **api:** serve ordered credit expiry cards in for you ([#60110](https://github.com/okou-ai/okou/issues/60110)) ([2b88603](https://github.com/okou-ai/okou/commit/2b8860310118af6bc50a6fa2e1ec85afeee71218))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.111.3
    * @okouai/core bumped to 8.1039.2
    * @okouai/pi-agent-runtime bumped to 1.59.69

## [11.64.2](https://github.com/okou-ai/okou/compare/cli-v11.64.1...cli-v11.64.2) (2026-12-26)


### Refactoring

* **local-agent:** remove legacy hook-based local-agent stack ([#59744](https://github.com/okou-ai/okou/issues/59744)) ([585b8cd](https://github.com/okou-ai/okou/commit/585b8cd4b28e52eb8fa80f13b2d99f548057ac44))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.111.2
    * @okouai/core bumped to 8.1039.1
    * @okouai/pi-agent-runtime bumped to 1.59.68

## [11.64.1](https://github.com/okou-ai/okou/compare/cli-v11.64.0...cli-v11.64.1) (2026-12-26)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1039.0
    * @okouai/pi-agent-runtime bumped to 1.59.67

## [11.64.0](https://github.com/okou-ai/okou/compare/cli-v11.63.4...cli-v11.64.0) (2026-12-26)


### Features

* enable uniform capability-driven android host support across clients ([#59855](https://github.com/okou-ai/okou/issues/59855)) ([8a5ea73](https://github.com/okou-ai/okou/commit/8a5ea73ea3656ddcc836e17a4b477f76ff900e38))


### Refactoring

* **cli:** require project unread completeness from the api ([#59885](https://github.com/okou-ai/okou/issues/59885)) ([86814e5](https://github.com/okou-ai/okou/commit/86814e564897f54c13074f3810c4975f5a41a3a1))

## [11.63.4](https://github.com/okou-ai/okou/compare/cli-v11.63.3...cli-v11.63.4) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.111.1
    * @okouai/core bumped to 8.1038.0
    * @okouai/pi-agent-runtime bumped to 1.59.66

## [11.63.3](https://github.com/okou-ai/okou/compare/cli-v11.63.2...cli-v11.63.3) (2026-12-25)


### Bug Fixes

* **connectors:** route managed feishu/lark reconnects to custom connector landing pages ([#59686](https://github.com/okou-ai/okou/issues/59686)) ([6667fac](https://github.com/okou-ai/okou/commit/6667faca215cd2198f6d46a6f15f40d44ce4a7bf))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.111.0
    * @okouai/core bumped to 8.1037.0
    * @okouai/pi-agent-runtime bumped to 1.59.65

## [11.63.2](https://github.com/okou-ai/okou/compare/cli-v11.63.1...cli-v11.63.2) (2026-12-25)


### Bug Fixes

* **browser:** honor explicit computer use for foreground chrome on mac ([#59747](https://github.com/okou-ai/okou/issues/59747)) ([6d13e66](https://github.com/okou-ai/okou/commit/6d13e66f66d951e65c907505e3684f6c674bd867))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1036.0
    * @okouai/pi-agent-runtime bumped to 1.59.64

## [11.63.1](https://github.com/okou-ai/okou/compare/cli-v11.63.0...cli-v11.63.1) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1035.0
    * @okouai/pi-agent-runtime bumped to 1.59.63

## [11.63.0](https://github.com/okou-ai/okou/compare/cli-v11.62.22...cli-v11.63.0) (2026-12-25)


### Features

* **remote:** wire svc:local-agent ls, read, and approvals to okou remote ([#59592](https://github.com/okou-ai/okou/issues/59592)) ([9544a37](https://github.com/okou-ai/okou/commit/9544a3747f207019e1ad2e2a2acbc412af1c5b79))

## [11.62.22](https://github.com/okou-ai/okou/compare/cli-v11.62.21...cli-v11.62.22) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1034.0
    * @okouai/pi-agent-runtime bumped to 1.59.62

## [11.62.21](https://github.com/okou-ai/okou/compare/cli-v11.62.20...cli-v11.62.21) (2026-12-25)


### Bug Fixes

* **api:** distinguish loop triggers from actual runs ([#59614](https://github.com/okou-ai/okou/issues/59614)) ([a95f3ad](https://github.com/okou-ai/okou/commit/a95f3ada148e43f459db07c339bcd08bb77a79bd))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.110.3
    * @okouai/core bumped to 8.1033.5
    * @okouai/pi-agent-runtime bumped to 1.59.61

## [11.62.20](https://github.com/okou-ai/okou/compare/cli-v11.62.19...cli-v11.62.20) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.110.2
    * @okouai/core bumped to 8.1033.4
    * @okouai/pi-agent-runtime bumped to 1.59.60

## [11.62.19](https://github.com/okou-ai/okou/compare/cli-v11.62.18...cli-v11.62.19) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1033.3
    * @okouai/pi-agent-runtime bumped to 1.59.59

## [11.62.18](https://github.com/okou-ai/okou/compare/cli-v11.62.17...cli-v11.62.18) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1033.2
    * @okouai/pi-agent-runtime bumped to 1.59.58

## [11.62.17](https://github.com/okou-ai/okou/compare/cli-v11.62.16...cli-v11.62.17) (2026-12-24)


### Bug Fixes

* **cli:** classify sdk request timeout as mcp command deadline ([#59408](https://github.com/okou-ai/okou/issues/59408)) ([7e799a4](https://github.com/okou-ai/okou/commit/7e799a40e22350df0a55b1beb0393426bca13923))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.110.1
    * @okouai/core bumped to 8.1033.1
    * @okouai/pi-agent-runtime bumped to 1.59.57

## [11.62.16](https://github.com/okou-ai/okou/compare/cli-v11.62.15...cli-v11.62.16) (2026-12-24)


### Bug Fixes

* **browser:** allow clicks past autofocus in new background chrome tabs ([#59404](https://github.com/okou-ai/okou/issues/59404)) ([8b5a6c6](https://github.com/okou-ai/okou/commit/8b5a6c696f59976f42004aa894bebcaa0e44746f))
* **browser:** guard native enter on new background chrome tabs ([#59340](https://github.com/okou-ai/okou/issues/59340)) ([e2c939a](https://github.com/okou-ai/okou/commit/e2c939a949cd9d7b04716346b8e393ce621e6880))
* **browser:** read and verify aria switches and checkboxes in chrome ([#59433](https://github.com/okou-ai/okou/issues/59433)) ([2f32c8d](https://github.com/okou-ai/okou/commit/2f32c8d3096e2e9865bc9c4d48593b0326ad7f5b))
* **browser:** stop guessing form submissions on chrome enter ([#59339](https://github.com/okou-ai/okou/issues/59339)) ([a2b2d36](https://github.com/okou-ai/okou/commit/a2b2d36dfe2f701a138b72a5bcd15e635a772d23))
* **chat:** preserve inline media and render explicit image layouts across clients ([#59410](https://github.com/okou-ai/okou/issues/59410)) ([bb203e0](https://github.com/okou-ai/okou/commit/bb203e0165408d7dc0d673be68bbc73ed2d1cc78))
* **chat:** scope unread indicators to the requested project ([#59342](https://github.com/okou-ai/okou/issues/59342)) ([0a27ac0](https://github.com/okou-ai/okou/commit/0a27ac0a34b55f97d03b3ab8360741407e8d5e64))
* **workflows:** restore recap cards when creating workflows in chat ([#59341](https://github.com/okou-ai/okou/issues/59341)) ([d864106](https://github.com/okou-ai/okou/commit/d864106d51c44c0759d942db7ec9b130fb617b32))


### Refactoring

* remove redundant timeouts and make mcp deadline tests deterministic ([#59431](https://github.com/okou-ai/okou/issues/59431)) ([77708c9](https://github.com/okou-ai/okou/commit/77708c92ab62662bf7d06b39b9b82e141c0f5047))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.110.0
    * @okouai/core bumped to 8.1033.0
    * @okouai/pi-agent-runtime bumped to 1.59.56

## [11.62.15](https://github.com/okou-ai/okou/compare/cli-v11.62.14...cli-v11.62.15) (2026-12-24)


### Bug Fixes

* **cli:** list the current chat's exact gmail mcp sender ([#59278](https://github.com/okou-ai/okou/issues/59278)) ([37bc853](https://github.com/okou-ai/okou/commit/37bc853dd9ab8a8fbe5926398c5c250fba28011b))
* **cli:** prefer official gmail mcp tools in connector discovery ([#59287](https://github.com/okou-ai/okou/issues/59287)) ([a6d5a17](https://github.com/okou-ai/okou/commit/a6d5a1712db87758ece862a649ccf21149e39d1a))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.109.4
    * @okouai/core bumped to 8.1032.5
    * @okouai/pi-agent-runtime bumped to 1.59.55

## [11.62.14](https://github.com/okou-ai/okou/compare/cli-v11.62.13...cli-v11.62.14) (2026-12-24)


### Bug Fixes

* **cli:** keep Mac Chrome bindings alive during snapshot bursts ([#59250](https://github.com/okou-ai/okou/issues/59250)) ([0994102](https://github.com/okou-ai/okou/commit/0994102adef5c2881e628ca30084fed3e23c139b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.109.3
    * @okouai/core bumped to 8.1032.4
    * @okouai/pi-agent-runtime bumped to 1.59.54

## [11.62.13](https://github.com/okou-ai/okou/compare/cli-v11.62.12...cli-v11.62.13) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.109.2
    * @okouai/core bumped to 8.1032.3
    * @okouai/pi-agent-runtime bumped to 1.59.53

## [11.62.12](https://github.com/okou-ai/okou/compare/cli-v11.62.11...cli-v11.62.12) (2026-12-24)


### Bug Fixes

* **app:** show the active harness version in technical run stats ([#59231](https://github.com/okou-ai/okou/issues/59231)) ([580bdae](https://github.com/okou-ai/okou/commit/580bdaed248a90f10587552b13af731cbb42f057))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.109.1
    * @okouai/core bumped to 8.1032.2
    * @okouai/pi-agent-runtime bumped to 1.59.52

## [11.62.11](https://github.com/okou-ai/okou/compare/cli-v11.62.10...cli-v11.62.11) (2026-12-24)


### Bug Fixes

* **chat:** fit gallery previews to images and group similar heights ([#59157](https://github.com/okou-ai/okou/issues/59157)) ([4fb3e38](https://github.com/okou-ai/okou/commit/4fb3e38c1bdf2cd4bbde781689a8fb27ca857e2c))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.109.0
    * @okouai/core bumped to 8.1032.1
    * @okouai/pi-agent-runtime bumped to 1.59.51

## [11.62.10](https://github.com/okou-ai/okou/compare/cli-v11.62.9...cli-v11.62.10) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.108.1
    * @okouai/core bumped to 8.1032.0
    * @okouai/pi-agent-runtime bumped to 1.59.50

## [11.62.9](https://github.com/okou-ai/okou/compare/cli-v11.62.8...cli-v11.62.9) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.108.0
    * @okouai/core bumped to 8.1031.0
    * @okouai/pi-agent-runtime bumped to 1.59.49

## [11.62.8](https://github.com/okou-ai/okou/compare/cli-v11.62.7...cli-v11.62.8) (2026-12-24)


### Refactoring

* retire legacy remote device directory readers outside ios ([#59084](https://github.com/okou-ai/okou/issues/59084)) ([15d99fc](https://github.com/okou-ai/okou/commit/15d99fc818fd9e52e07d3bfa4eae8adf90827e96))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.107.0
    * @okouai/core bumped to 8.1030.2
    * @okouai/pi-agent-runtime bumped to 1.59.48

## [11.62.7](https://github.com/okou-ai/okou/compare/cli-v11.62.6...cli-v11.62.7) (2026-12-24)


### Bug Fixes

* omit sender attribution in integration dms to yourself ([#59093](https://github.com/okou-ai/okou/issues/59093)) ([123dd51](https://github.com/okou-ai/okou/commit/123dd51325caea8d4ea9d0ff7c803c348781c4de))

## [11.62.6](https://github.com/okou-ai/okou/compare/cli-v11.62.5...cli-v11.62.6) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.106.1
    * @okouai/core bumped to 8.1030.1
    * @okouai/pi-agent-runtime bumped to 1.59.47

## [11.62.5](https://github.com/okou-ai/okou/compare/cli-v11.62.4...cli-v11.62.5) (2026-12-23)


### Refactoring

* retire the vm6.ai preview domain ([#59067](https://github.com/okou-ai/okou/issues/59067)) ([525723d](https://github.com/okou-ai/okou/commit/525723d518938fcd6b2bdefaa4a9bf374f9f8358))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.106.0
    * @okouai/connectors bumped to 3.38.2
    * @okouai/core bumped to 8.1030.0
    * @okouai/pi-agent-runtime bumped to 1.59.46

## [11.62.4](https://github.com/okou-ai/okou/compare/cli-v11.62.3...cli-v11.62.4) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.105.1
    * @okouai/core bumped to 8.1029.1
    * @okouai/pi-agent-runtime bumped to 1.59.45

## [11.62.3](https://github.com/okou-ai/okou/compare/cli-v11.62.2...cli-v11.62.3) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.105.0
    * @okouai/core bumped to 8.1029.0
    * @okouai/pi-agent-runtime bumped to 1.59.44

## [11.62.2](https://github.com/okou-ai/okou/compare/cli-v11.62.1...cli-v11.62.2) (2026-12-23)


### Bug Fixes

* **browser:** confirm chrome clicks across scrolling and navigation ([#58981](https://github.com/okou-ai/okou/issues/58981)) ([6381b2d](https://github.com/okou-ai/okou/commit/6381b2d6e86e553f23fb7d33603bab16dd2ee7e6))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.104.0
    * @okouai/core bumped to 8.1028.0
    * @okouai/pi-agent-runtime bumped to 1.59.43

## [11.62.1](https://github.com/okou-ai/okou/compare/cli-v11.62.0...cli-v11.62.1) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.103.1
    * @okouai/core bumped to 8.1027.1
    * @okouai/pi-agent-runtime bumped to 1.59.42

## [11.62.0](https://github.com/okou-ai/okou/compare/cli-v11.61.0...cli-v11.62.0) (2026-12-23)


### Features

* support both remote device kind formats across clients ([#58877](https://github.com/okou-ai/okou/issues/58877)) ([dd2aafc](https://github.com/okou-ai/okou/commit/dd2aafc0a6287cf153965e2fda3db78d192781a4))


### Bug Fixes

* **workflows:** confirm the gmail mailbox before activating triggers ([#58821](https://github.com/okou-ai/okou/issues/58821)) ([4399804](https://github.com/okou-ai/okou/commit/43998043b0735c0a3bb562db5a2b58aec3d931ce))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.103.0
    * @okouai/core bumped to 8.1027.0
    * @okouai/pi-agent-runtime bumped to 1.59.41

## [11.61.0](https://github.com/okou-ai/okou/compare/cli-v11.60.1...cli-v11.61.0) (2026-12-23)


### Features

* **browser:** run chrome profile commands through agent-browser ([#58899](https://github.com/okou-ai/okou/issues/58899)) ([484a72d](https://github.com/okou-ai/okou/commit/484a72d62f56a4417515a81db849bd3217475928))

## [11.60.1](https://github.com/okou-ai/okou/compare/cli-v11.60.0...cli-v11.60.1) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.102.0
    * @okouai/core bumped to 8.1026.1
    * @okouai/pi-agent-runtime bumped to 1.59.40

## [11.60.0](https://github.com/okou-ai/okou/compare/cli-v11.59.3...cli-v11.60.0) (2026-12-23)


### Features

* **browser:** unify cloud and chrome page controls on upstream agent-browser ([#58766](https://github.com/okou-ai/okou/issues/58766)) ([54dbc57](https://github.com/okou-ai/okou/commit/54dbc57415efddfa4d91d05da7770c9bc9b4a35d))


### Refactoring

* retire the lark official bot integration ([#58868](https://github.com/okou-ai/okou/issues/58868)) ([f04f452](https://github.com/okou-ai/okou/commit/f04f452fe25e64725afaf908bc87daf33023f939))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.101.1
    * @okouai/core bumped to 8.1026.0
    * @okouai/pi-agent-runtime bumped to 1.59.39

## [11.59.3](https://github.com/okou-ai/okou/compare/cli-v11.59.2...cli-v11.59.3) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.101.0
    * @okouai/core bumped to 8.1025.3
    * @okouai/pi-agent-runtime bumped to 1.59.38

## [11.59.2](https://github.com/okou-ai/okou/compare/cli-v11.59.1...cli-v11.59.2) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.100.0
    * @okouai/core bumped to 8.1025.2
    * @okouai/pi-agent-runtime bumped to 1.59.37

## [11.59.1](https://github.com/okou-ai/okou/compare/cli-v11.59.0...cli-v11.59.1) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1025.1
    * @okouai/pi-agent-runtime bumped to 1.59.36

## [11.59.0](https://github.com/okou-ai/okou/compare/cli-v11.58.0...cli-v11.59.0) (2026-12-22)


### Features

* **subscriptions:** collect usage during runs and report codex credit expiry ([#58597](https://github.com/okou-ai/okou/issues/58597)) ([fdb6294](https://github.com/okou-ai/okou/commit/fdb62946143731b195b7423f51ec597e0b08d8eb))


### Bug Fixes

* **desktop:** prevent silent corruption of chrome number fields ([#58720](https://github.com/okou-ai/okou/issues/58720)) ([b8eb3b8](https://github.com/okou-ai/okou/commit/b8eb3b8d0f194935db2546e01e179a6a30090e5a))


### Refactoring

* remove expired deployment compatibility ([#58731](https://github.com/okou-ai/okou/issues/58731)) ([e4c47bf](https://github.com/okou-ai/okou/commit/e4c47bf5141f75e12d828adf842e26029063e3bf))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.99.0
    * @okouai/core bumped to 8.1025.0
    * @okouai/pi-agent-runtime bumped to 1.59.35

## [11.58.0](https://github.com/okou-ai/okou/compare/cli-v11.57.3...cli-v11.58.0) (2026-12-22)


### Features

* **api:** authorize android hosts through standard control and network grants ([#58535](https://github.com/okou-ai/okou/issues/58535)) ([21a263d](https://github.com/okou-ai/okou/commit/21a263dd97f6236c44071b24b2663266c1731472))


### Bug Fixes

* **desktop:** reuse computer control for all chrome extension actions ([#58667](https://github.com/okou-ai/okou/issues/58667)) ([213c8dc](https://github.com/okou-ai/okou/commit/213c8dcf520bd79071dfaa0b4b9e6527397e612d))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.98.0
    * @okouai/connectors bumped to 3.38.1
    * @okouai/core bumped to 8.1024.0
    * @okouai/pi-agent-runtime bumped to 1.59.34

## [11.57.3](https://github.com/okou-ai/okou/compare/cli-v11.57.2...cli-v11.57.3) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.97.5
    * @okouai/core bumped to 8.1023.0
    * @okouai/pi-agent-runtime bumped to 1.59.33

## [11.57.2](https://github.com/okou-ai/okou/compare/cli-v11.57.1...cli-v11.57.2) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.97.4
    * @okouai/connectors bumped to 3.38.0
    * @okouai/core bumped to 8.1022.0
    * @okouai/pi-agent-runtime bumped to 1.59.32

## [11.57.1](https://github.com/okou-ai/okou/compare/cli-v11.57.0...cli-v11.57.1) (2026-12-22)


### Bug Fixes

* skip unfunded auto cron slots and show the last trigger outcome ([#58493](https://github.com/okou-ai/okou/issues/58493)) ([5fac48d](https://github.com/okou-ai/okou/commit/5fac48dbff8f42e3136470cbcacc553f5adb5965))


### Refactoring

* **node:** share v3 host handlers and retire exact tcp grants ([#58516](https://github.com/okou-ai/okou/issues/58516)) ([ff793af](https://github.com/okou-ai/okou/commit/ff793af32b67b44b2054fcf2c6e203ce2fbd8f77))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.97.3
    * @okouai/core bumped to 8.1021.0
    * @okouai/pi-agent-runtime bumped to 1.59.31

## [11.57.0](https://github.com/okou-ai/okou/compare/cli-v11.56.2...cli-v11.57.0) (2026-12-22)


### Features

* **desktop:** name new chrome tab groups after the task ([#58544](https://github.com/okou-ai/okou/issues/58544)) ([8bf6592](https://github.com/okou-ai/okou/commit/8bf6592b68ddb792d1b0c1b59321a9708e02c79a))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.97.2
    * @okouai/core bumped to 8.1020.0
    * @okouai/pi-agent-runtime bumped to 1.59.30

## [11.56.2](https://github.com/okou-ai/okou/compare/cli-v11.56.1...cli-v11.56.2) (2026-12-22)


### Refactoring

* **api:** remove cross-request memory caches ([#58440](https://github.com/okou-ai/okou/issues/58440)) ([3417fa4](https://github.com/okou-ai/okou/commit/3417fa4d35779161d5e2d179549d88d00c030f97))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.97.1
    * @okouai/connectors bumped to 3.37.3
    * @okouai/core bumped to 8.1019.2
    * @okouai/pi-agent-runtime bumped to 1.59.29

## [11.56.1](https://github.com/okou-ai/okou/compare/cli-v11.56.0...cli-v11.56.1) (2026-12-22)


### Bug Fixes

* **desktop:** transfer oversized chrome snapshots in chunks ([#58521](https://github.com/okou-ai/okou/issues/58521)) ([784752b](https://github.com/okou-ai/okou/commit/784752b30b0321d153ae579fc1d2e04acc7dc2d0))


### Refactoring

* **auth:** keep only conditional permissions in run tokens ([#58481](https://github.com/okou-ai/okou/issues/58481)) ([f7c1a21](https://github.com/okou-ai/okou/commit/f7c1a2191a937a2ae5641cdcfac0f18a4212c72f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.97.0
    * @okouai/core bumped to 8.1019.1
    * @okouai/pi-agent-runtime bumped to 1.59.28

## [11.56.0](https://github.com/okou-ai/okou/compare/cli-v11.55.0...cli-v11.56.0) (2026-12-22)


### Features

* recognize restricted android node hosts across device directories ([#58417](https://github.com/okou-ai/okou/issues/58417)) ([35c7303](https://github.com/okou-ai/okou/commit/35c7303e6c0ef5cbfcd4bad4930e6d0d62d5253d))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.96.0
    * @okouai/connectors bumped to 3.37.2
    * @okouai/core bumped to 8.1019.0
    * @okouai/pi-agent-runtime bumped to 1.59.27

## [11.55.0](https://github.com/okou-ai/okou/compare/cli-v11.54.2...cli-v11.55.0) (2026-12-22)


### Features

* **desktop:** add scoped chrome actions and file transfers ([#58434](https://github.com/okou-ai/okou/issues/58434)) ([83126ff](https://github.com/okou-ai/okou/commit/83126ff52616ae1a35e4669333304a2c9176ce91))


### Refactoring

* **node:** switch hosts and thread pipes to the shared v3 protocol ([#58455](https://github.com/okou-ai/okou/issues/58455)) ([09d1e28](https://github.com/okou-ai/okou/commit/09d1e28a7c60460659813a0cbd210a29de40ec13))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.95.0
    * @okouai/core bumped to 8.1018.1
    * @okouai/pi-agent-runtime bumped to 1.59.26

## [11.54.2](https://github.com/okou-ai/okou/compare/cli-v11.54.1...cli-v11.54.2) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.94.0
    * @okouai/core bumped to 8.1018.0
    * @okouai/pi-agent-runtime bumped to 1.59.25

## [11.54.1](https://github.com/okou-ai/okou/compare/cli-v11.54.0...cli-v11.54.1) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.93.0
    * @okouai/core bumped to 8.1017.1
    * @okouai/pi-agent-runtime bumped to 1.59.24

## [11.54.0](https://github.com/okou-ai/okou/compare/cli-v11.53.1...cli-v11.54.0) (2026-12-22)


### Features

* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))


### Refactoring

* remove mail batch send and bounce status feature switches ([#58094](https://github.com/okou-ai/okou/issues/58094)) ([11d16d6](https://github.com/okou-ai/okou/commit/11d16d6c1055b23c762a57ff08b96cee2a68a7d7))


### Performance Improvements

* **cli:** reduce round trips for connector checks ([#58328](https://github.com/okou-ai/okou/issues/58328)) ([f0e07c0](https://github.com/okou-ai/okou/commit/f0e07c014ca8a3b9850ba89417f687fcfdb8211f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.92.0
    * @okouai/core bumped to 8.1017.0
    * @okouai/pi-agent-runtime bumped to 1.59.23

## [11.53.1](https://github.com/okou-ai/okou/compare/cli-v11.53.0...cli-v11.53.1) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.91.1
    * @okouai/connectors bumped to 3.37.1
    * @okouai/core bumped to 8.1016.1
    * @okouai/pi-agent-runtime bumped to 1.59.22

## [11.53.0](https://github.com/okou-ai/okou/compare/cli-v11.52.2...cli-v11.53.0) (2026-12-21)


### Features

* support per-question skipping and write-in answers in web chat ([#58218](https://github.com/okou-ai/okou/issues/58218)) ([1f65c6e](https://github.com/okou-ai/okou/commit/1f65c6e46c4d54ef1cbc2a33e51f0a864aea61bc))


### Refactoring

* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.91.0
    * @okouai/core bumped to 8.1016.0
    * @okouai/pi-agent-runtime bumped to 1.59.21

## [11.52.2](https://github.com/okou-ai/okou/compare/cli-v11.52.1...cli-v11.52.2) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.90.0
    * @okouai/core bumped to 8.1015.2
    * @okouai/pi-agent-runtime bumped to 1.59.20

## [11.52.1](https://github.com/okou-ai/okou/compare/cli-v11.52.0...cli-v11.52.1) (2026-12-21)


### Refactoring

* retire sandbox leases in favor of thread nodes (release 3) ([#58031](https://github.com/okou-ai/okou/issues/58031)) ([61248bf](https://github.com/okou-ai/okou/commit/61248bfc57630dee400d2b10203dc68bf62e9ce0))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.89.0
    * @okouai/core bumped to 8.1015.1
    * @okouai/pi-agent-runtime bumped to 1.59.19

## [11.52.0](https://github.com/okou-ai/okou/compare/cli-v11.51.0...cli-v11.52.0) (2026-12-21)


### Features

* **api:** support native gmail mcp forwarding with google approvals ([#58111](https://github.com/okou-ai/okou/issues/58111)) ([3db77d6](https://github.com/okou-ai/okou/commit/3db77d68dfb6d0f65493f5c745652b92304804a2))
* **app:** add seven styles to the 3d & technical image category ([#57592](https://github.com/okou-ai/okou/issues/57592)) ([f0c7782](https://github.com/okou-ai/okou/commit/f0c7782edcd6499e1ca1bee60d3466d4bbb09f17))


### Bug Fixes

* remove global chat form guidance and preserve native codex choices ([#57926](https://github.com/okou-ai/okou/issues/57926)) ([f08113b](https://github.com/okou-ai/okou/commit/f08113bced7fa9992c0da53215c445aa9ae5367a))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.88.0
    * @okouai/connectors bumped to 3.37.0
    * @okouai/core bumped to 8.1015.0
    * @okouai/pi-agent-runtime bumped to 1.59.18

## [11.51.0](https://github.com/okou-ai/okou/compare/cli-v11.50.2...cli-v11.51.0) (2026-12-21)


### Features

* **app:** add six material finish styles to product & material ([#57650](https://github.com/okou-ai/okou/issues/57650)) ([a8e3cb4](https://github.com/okou-ai/okou/commit/a8e3cb499917f45c5af9cbd4349ccd6e90327896))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1014.0
    * @okouai/pi-agent-runtime bumped to 1.59.17

## [11.50.2](https://github.com/okou-ai/okou/compare/cli-v11.50.1...cli-v11.50.2) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.87.0
    * @okouai/core bumped to 8.1013.0
    * @okouai/pi-agent-runtime bumped to 1.59.16

## [11.50.1](https://github.com/okou-ai/okou/compare/cli-v11.50.0...cli-v11.50.1) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1012.0
    * @okouai/pi-agent-runtime bumped to 1.59.15

## [11.50.0](https://github.com/okou-ai/okou/compare/cli-v11.49.1...cli-v11.50.0) (2026-12-20)


### Features

* connect sandbox services through run-owned thread nodes ([#58002](https://github.com/okou-ai/okou/issues/58002)) ([99e338e](https://github.com/okou-ai/okou/commit/99e338ebcffa77a1daaa6a29f7ff26d1d6743abe))


### Refactoring

* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.86.0
    * @okouai/core bumped to 8.1011.0
    * @okouai/pi-agent-runtime bumped to 1.59.14

## [11.49.1](https://github.com/okou-ai/okou/compare/cli-v11.49.0...cli-v11.49.1) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.85.0
    * @okouai/core bumped to 8.1010.0
    * @okouai/pi-agent-runtime bumped to 1.59.13

## [11.49.0](https://github.com/okou-ai/okou/compare/cli-v11.48.1...cli-v11.49.0) (2026-12-20)


### Features

* **api:** use workers for previews, add lab routing and fix app store connect signing ([#57936](https://github.com/okou-ai/okou/issues/57936)) ([2f15667](https://github.com/okou-ai/okou/commit/2f15667d817dff79edd7cf024f76602ddd297c07))


### Performance Improvements

* load system guides on demand instead of mounting startup skills ([#57967](https://github.com/okou-ai/okou/issues/57967)) ([a85b883](https://github.com/okou-ai/okou/commit/a85b883f6be35516bf40996d1e388b88ca7f8701))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.84.0
    * @okouai/connectors bumped to 3.36.0
    * @okouai/core bumped to 8.1009.0
    * @okouai/pi-agent-runtime bumped to 1.59.12

## [11.48.1](https://github.com/okou-ai/okou/compare/cli-v11.48.0...cli-v11.48.1) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.83.0
    * @okouai/core bumped to 8.1008.0
    * @okouai/pi-agent-runtime bumped to 1.59.11

## [11.48.0](https://github.com/okou-ai/okou/compare/cli-v11.47.6...cli-v11.48.0) (2026-12-20)


### Features

* **cli:** show personal subscription token usage ([#57927](https://github.com/okou-ai/okou/issues/57927)) ([87f905c](https://github.com/okou-ai/okou/commit/87f905cc8b28b0015f9646b4ede031365fb5a4a2))


### Performance Improvements

* **cli:** batch whoami permission metadata in the run account inventory ([#57932](https://github.com/okou-ai/okou/issues/57932)) ([9bf09cc](https://github.com/okou-ai/okou/commit/9bf09cc697c370ead39659fed66459aa91d68784))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.82.0
    * @okouai/connectors bumped to 3.35.0
    * @okouai/core bumped to 8.1007.0
    * @okouai/pi-agent-runtime bumped to 1.59.10

## [11.47.6](https://github.com/okou-ai/okou/compare/cli-v11.47.5...cli-v11.47.6) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1006.1
    * @okouai/pi-agent-runtime bumped to 1.59.9

## [11.47.5](https://github.com/okou-ai/okou/compare/cli-v11.47.4...cli-v11.47.5) (2026-12-20)


### Bug Fixes

* **api:** use fetch defaults for outbound redirects across runtimes ([#57888](https://github.com/okou-ai/okou/issues/57888)) ([b0a4835](https://github.com/okou-ai/okou/commit/b0a483515ab5f585ca4fc216804d6557c5165415))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.81.0
    * @okouai/connectors bumped to 3.34.2
    * @okouai/core bumped to 8.1006.0
    * @okouai/pi-agent-runtime bumped to 1.59.8

## [11.47.4](https://github.com/okou-ai/okou/compare/cli-v11.47.3...cli-v11.47.4) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.80.1
    * @okouai/core bumped to 8.1005.1
    * @okouai/pi-agent-runtime bumped to 1.59.7

## [11.47.3](https://github.com/okou-ai/okou/compare/cli-v11.47.2...cli-v11.47.3) (2026-12-19)


### Bug Fixes

* stop repeated tunnel renewals and simplify v3 session handling ([#57817](https://github.com/okou-ai/okou/issues/57817)) ([1d80bb8](https://github.com/okou-ai/okou/commit/1d80bb8d5d0e56ca0de4636280e19bcd6e38af9c))


### Refactoring

* **chat:** resolve selected run resources on demand through the cli ([#57815](https://github.com/okou-ai/okou/issues/57815)) ([12e4cc7](https://github.com/okou-ai/okou/commit/12e4cc78b3dfd19c84cc19ab95cde27e8ad39663))
* **node:** make tunnel v3 the only transport ([#57767](https://github.com/okou-ai/okou/issues/57767)) ([48c9af8](https://github.com/okou-ai/okou/commit/48c9af8ece6abbfaae13172686da0d2495260c80))
* remove expired deployment compatibility ([#57872](https://github.com/okou-ai/okou/issues/57872)) ([3bedc5d](https://github.com/okou-ai/okou/commit/3bedc5d776f7a9c689bcf2781fe61279833d568e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.80.0
    * @okouai/core bumped to 8.1005.0
    * @okouai/pi-agent-runtime bumped to 1.59.6

## [11.47.2](https://github.com/okou-ai/okou/compare/cli-v11.47.1...cli-v11.47.2) (2026-12-19)


### Bug Fixes

* deliver connector Inner Voice hints without steering the agent ([#57805](https://github.com/okou-ai/okou/issues/57805)) ([a043b27](https://github.com/okou-ai/okou/commit/a043b274fbe1247177fa5942108c29ed377f57eb))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.79.1
    * @okouai/core bumped to 8.1004.2
    * @okouai/pi-agent-runtime bumped to 1.59.5

## [11.47.1](https://github.com/okou-ai/okou/compare/cli-v11.47.0...cli-v11.47.1) (2026-12-19)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.79.0
    * @okouai/core bumped to 8.1004.1
    * @okouai/pi-agent-runtime bumped to 1.59.4

## [11.47.0](https://github.com/okou-ai/okou/compare/cli-v11.46.0...cli-v11.47.0) (2026-12-19)


### Features

* **cli:** generate connector skills from mcp tool discovery ([#57760](https://github.com/okou-ai/okou/issues/57760)) ([2cdad75](https://github.com/okou-ai/okou/commit/2cdad751824f659eda71dd0c29af4b258d2dee62))

## [11.46.0](https://github.com/okou-ai/okou/compare/cli-v11.45.2...cli-v11.46.0) (2026-12-19)


### Features

* review remote permissions in batches and choose grant durations ([#57698](https://github.com/okou-ai/okou/issues/57698)) ([f8a4517](https://github.com/okou-ai/okou/commit/f8a4517addf30e0762f371198e6d663f7985648f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.78.0
    * @okouai/core bumped to 8.1004.0
    * @okouai/pi-agent-runtime bumped to 1.59.3

## [11.45.2](https://github.com/okou-ai/okou/compare/cli-v11.45.1...cli-v11.45.2) (2026-12-19)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/pi-agent-runtime bumped to 1.59.2

## [11.45.1](https://github.com/okou-ai/okou/compare/cli-v11.45.0...cli-v11.45.1) (2026-12-19)


### Bug Fixes

* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.76.1
    * @okouai/core bumped to 8.1002.0
    * @okouai/pi-agent-runtime bumped to 1.59.1

## [11.45.0](https://github.com/okou-ai/okou/compare/cli-v11.44.1...cli-v11.45.0) (2026-12-18)


### Features

* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))


### Bug Fixes

* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.76.0
    * @okouai/core bumped to 8.1001.0
    * @okouai/pi-agent-runtime bumped to 1.59.0

## [11.44.1](https://github.com/okou-ai/okou/compare/cli-v11.44.0...cli-v11.44.1) (2026-12-18)


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.75.0
    * @okouai/core bumped to 8.1000.0
    * @okouai/pi-agent-runtime bumped to 1.58.15

## [11.44.0](https://github.com/okou-ai/okou/compare/cli-v11.43.2...cli-v11.44.0) (2026-12-18)


### Features

* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.74.0
    * @okouai/core bumped to 8.999.0
    * @okouai/pi-agent-runtime bumped to 1.58.14

## [11.43.2](https://github.com/okou-ai/okou/compare/cli-v11.43.1...cli-v11.43.2) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.73.0
    * @okouai/core bumped to 8.998.2
    * @okouai/pi-agent-runtime bumped to 1.58.13

## [11.43.1](https://github.com/okou-ai/okou/compare/cli-v11.43.0...cli-v11.43.1) (2026-12-18)


### Bug Fixes

* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.72.1
    * @okouai/core bumped to 8.998.1
    * @okouai/pi-agent-runtime bumped to 1.58.12

## [11.43.0](https://github.com/okou-ai/okou/compare/cli-v11.42.0...cli-v11.43.0) (2026-12-18)


### Features

* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))


### Bug Fixes

* **cli:** guide agents to native input before browser takeover ([#57591](https://github.com/okou-ai/okou/issues/57591)) ([9557feb](https://github.com/okou-ai/okou/commit/9557feb6796ab5c499235fd3b11d26e2312d553b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.72.0
    * @okouai/core bumped to 8.998.0
    * @okouai/pi-agent-runtime bumped to 1.58.11

## [11.42.0](https://github.com/okou-ai/okou/compare/cli-v11.41.0...cli-v11.42.0) (2026-12-18)


### Features

* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))


### Bug Fixes

* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))
* **runner:** validate mcp endpoints against the trusted request authority ([#57571](https://github.com/okou-ai/okou/issues/57571)) ([a2b92f0](https://github.com/okou-ai/okou/commit/a2b92f0a8de36b096cc0b983f27cf61f22d43866))


### Refactoring

* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.71.0
    * @okouai/core bumped to 8.997.1
    * @okouai/pi-agent-runtime bumped to 1.58.10

## [11.41.0](https://github.com/okou-ai/okou/compare/cli-v11.40.0...cli-v11.41.0) (2026-12-18)


### Features

* **app:** add eight material & finish cube covers and move screen print to poster ([#57474](https://github.com/okou-ai/okou/issues/57474)) ([131796f](https://github.com/okou-ai/okou/commit/131796fa6bcafc4b9a497157390374a4411df7cc))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.997.0
    * @okouai/pi-agent-runtime bumped to 1.58.9

## [11.40.0](https://github.com/okou-ai/okou/compare/cli-v11.39.3...cli-v11.40.0) (2026-12-18)


### Features

* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))


### Bug Fixes

* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.70.0
    * @okouai/core bumped to 8.996.0
    * @okouai/pi-agent-runtime bumped to 1.58.8

## [11.39.3](https://github.com/okou-ai/okou/compare/cli-v11.39.2...cli-v11.39.3) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.69.0
    * @okouai/connectors bumped to 3.34.1
    * @okouai/core bumped to 8.995.0
    * @okouai/pi-agent-runtime bumped to 1.58.7

## [11.39.2](https://github.com/okou-ai/okou/compare/cli-v11.39.1...cli-v11.39.2) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.68.0
    * @okouai/connectors bumped to 3.34.0
    * @okouai/core bumped to 8.994.0
    * @okouai/pi-agent-runtime bumped to 1.58.6

## [11.39.1](https://github.com/okou-ai/okou/compare/cli-v11.39.0...cli-v11.39.1) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.993.0
    * @okouai/pi-agent-runtime bumped to 1.58.5

## [11.39.0](https://github.com/okou-ai/okou/compare/cli-v11.38.1...cli-v11.39.0) (2026-12-17)


### Features

* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))


### Bug Fixes

* **api:** enforce the r2 single-request size limit on direct uploads ([#57413](https://github.com/okou-ai/okou/issues/57413)) ([dbaac48](https://github.com/okou-ai/okou/commit/dbaac48f5cf1b84f15711de3791daed78f68715e))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))


### Refactoring

* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.67.0
    * @okouai/connectors bumped to 3.33.1
    * @okouai/core bumped to 8.992.0
    * @okouai/pi-agent-runtime bumped to 1.58.4

## [11.38.1](https://github.com/okou-ai/okou/compare/cli-v11.38.0...cli-v11.38.1) (2026-12-17)


### Refactoring

* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.66.1
    * @okouai/core bumped to 8.991.1
    * @okouai/pi-agent-runtime bumped to 1.58.3

## [11.38.0](https://github.com/okou-ai/okou/compare/cli-v11.37.1...cli-v11.38.0) (2026-12-17)


### Features

* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))


### Bug Fixes

* clarify connector permission approval guidance in prompt and cli ([#57337](https://github.com/okou-ai/okou/issues/57337)) ([7075909](https://github.com/okou-ai/okou/commit/7075909598b36d56be9755ad5c005712f3f11f9c))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.66.0
    * @okouai/core bumped to 8.991.0
    * @okouai/pi-agent-runtime bumped to 1.58.2

## [11.37.1](https://github.com/okou-ai/okou/compare/cli-v11.37.0...cli-v11.37.1) (2026-12-17)


### Bug Fixes

* **api:** prevent generic gmail draft edits from dropping attachments ([#57338](https://github.com/okou-ai/okou/issues/57338)) ([1eb0f44](https://github.com/okou-ai/okou/commit/1eb0f44d8ec133045c071169c6a4e662e2c55546))


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.65.0
    * @okouai/core bumped to 8.990.1
    * @okouai/pi-agent-runtime bumped to 1.58.1

## [11.37.0](https://github.com/okou-ai/okou/compare/cli-v11.36.1...cli-v11.37.0) (2026-12-17)


### Features

* **api:** restrict workspace agent credentials and background reads ([#57326](https://github.com/okou-ai/okou/issues/57326)) ([c84df7b](https://github.com/okou-ai/okou/commit/c84df7b2e888d48e1c677a717a22d321fbd07157))
* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.64.0
    * @okouai/core bumped to 8.990.0
    * @okouai/pi-agent-runtime bumped to 1.58.0

## [11.36.1](https://github.com/okou-ai/okou/compare/cli-v11.36.0...cli-v11.36.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.989.0
    * @okouai/pi-agent-runtime bumped to 1.57.27

## [11.36.0](https://github.com/okou-ai/okou/compare/cli-v11.35.7...cli-v11.36.0) (2026-12-17)


### Features

* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.63.0
    * @okouai/connectors bumped to 3.33.0
    * @okouai/core bumped to 8.988.1
    * @okouai/pi-agent-runtime bumped to 1.57.26

## [11.35.7](https://github.com/okou-ai/okou/compare/cli-v11.35.6...cli-v11.35.7) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.988.0
    * @okouai/pi-agent-runtime bumped to 1.57.25

## [11.35.6](https://github.com/okou-ai/okou/compare/cli-v11.35.5...cli-v11.35.6) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.62.0
    * @okouai/core bumped to 8.987.1
    * @okouai/pi-agent-runtime bumped to 1.57.24

## [11.35.5](https://github.com/okou-ai/okou/compare/cli-v11.35.4...cli-v11.35.5) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.987.0
    * @okouai/pi-agent-runtime bumped to 1.57.23

## [11.35.4](https://github.com/okou-ai/okou/compare/cli-v11.35.3...cli-v11.35.4) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.61.4
    * @okouai/core bumped to 8.986.4
    * @okouai/pi-agent-runtime bumped to 1.57.22

## [11.35.3](https://github.com/okou-ai/okou/compare/cli-v11.35.2...cli-v11.35.3) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.61.3
    * @okouai/core bumped to 8.986.3
    * @okouai/pi-agent-runtime bumped to 1.57.21

## [11.35.2](https://github.com/okou-ai/okou/compare/cli-v11.35.1...cli-v11.35.2) (2026-12-17)


### Refactoring

* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.61.2
    * @okouai/core bumped to 8.986.2
    * @okouai/pi-agent-runtime bumped to 1.57.20

## [11.35.1](https://github.com/okou-ai/okou/compare/cli-v11.35.0...cli-v11.35.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.61.1
    * @okouai/core bumped to 8.986.1
    * @okouai/pi-agent-runtime bumped to 1.57.19

## [11.35.0](https://github.com/okou-ai/okou/compare/cli-v11.34.2...cli-v11.35.0) (2026-12-16)


### Features

* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.61.0
    * @okouai/core bumped to 8.986.0
    * @okouai/pi-agent-runtime bumped to 1.57.18

## [11.34.2](https://github.com/okou-ai/okou/compare/cli-v11.34.1...cli-v11.34.2) (2026-12-16)


### Refactoring

* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.60.1
    * @okouai/core bumped to 8.985.1
    * @okouai/pi-agent-runtime bumped to 1.57.17

## [11.34.1](https://github.com/okou-ai/okou/compare/cli-v11.34.0...cli-v11.34.1) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.60.0
    * @okouai/core bumped to 8.985.0
    * @okouai/pi-agent-runtime bumped to 1.57.16

## [11.34.0](https://github.com/okou-ai/okou/compare/cli-v11.33.1...cli-v11.34.0) (2026-12-16)


### Features

* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.59.0
    * @okouai/core bumped to 8.984.0
    * @okouai/pi-agent-runtime bumped to 1.57.15

## [11.33.1](https://github.com/okou-ai/okou/compare/cli-v11.33.0...cli-v11.33.1) (2026-12-16)


### Bug Fixes

* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.58.0
    * @okouai/core bumped to 8.983.0
    * @okouai/pi-agent-runtime bumped to 1.57.14

## [11.33.0](https://github.com/okou-ai/okou/compare/cli-v11.32.0...cli-v11.33.0) (2026-12-16)


### Features

* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.57.0
    * @okouai/core bumped to 8.982.0
    * @okouai/pi-agent-runtime bumped to 1.57.13

## [11.32.0](https://github.com/okou-ai/okou/compare/cli-v11.31.3...cli-v11.32.0) (2026-12-16)


### Features

* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))


### Refactoring

* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.56.0
    * @okouai/core bumped to 8.981.0
    * @okouai/pi-agent-runtime bumped to 1.57.12

## [11.31.3](https://github.com/okou-ai/okou/compare/cli-v11.31.2...cli-v11.31.3) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.55.0
    * @okouai/core bumped to 8.980.0
    * @okouai/pi-agent-runtime bumped to 1.57.11

## [11.31.2](https://github.com/okou-ai/okou/compare/cli-v11.31.1...cli-v11.31.2) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.54.0
    * @okouai/core bumped to 8.979.0
    * @okouai/pi-agent-runtime bumped to 1.57.10

## [11.31.1](https://github.com/okou-ai/okou/compare/cli-v11.31.0...cli-v11.31.1) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.978.1
    * @okouai/pi-agent-runtime bumped to 1.57.9

## [11.31.0](https://github.com/okou-ai/okou/compare/cli-v11.30.0...cli-v11.31.0) (2026-12-16)


### Features

* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.978.0
    * @okouai/pi-agent-runtime bumped to 1.57.8

## [11.30.0](https://github.com/okou-ai/okou/compare/cli-v11.29.6...cli-v11.30.0) (2026-12-16)


### Features

* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* **presentation:** deliver pptx from selected html-only templates ([#56891](https://github.com/okou-ai/okou/issues/56891)) ([2532014](https://github.com/okou-ai/okou/commit/2532014cb3a1ef1a2e7c34c7850ee8d2952a4068))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.53.0
    * @okouai/core bumped to 8.977.0
    * @okouai/pi-agent-runtime bumped to 1.57.7

## [11.29.6](https://github.com/okou-ai/okou/compare/cli-v11.29.5...cli-v11.29.6) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.52.0
    * @okouai/core bumped to 8.976.0
    * @okouai/pi-agent-runtime bumped to 1.57.6

## [11.29.5](https://github.com/okou-ai/okou/compare/cli-v11.29.4...cli-v11.29.5) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.51.2
    * @okouai/core bumped to 8.975.2
    * @okouai/pi-agent-runtime bumped to 1.57.5

## [11.29.4](https://github.com/okou-ai/okou/compare/cli-v11.29.3...cli-v11.29.4) (2026-12-16)


### Refactoring

* eliminate forwarding adapters and single-caller wrappers across api, platform, cli, and connectors ([#56829](https://github.com/okou-ai/okou/issues/56829)) ([437fa43](https://github.com/okou-ai/okou/commit/437fa43dc14d9d4fc7be9f3bb643615c27a21999))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.51.1
    * @okouai/connectors bumped to 3.32.9
    * @okouai/core bumped to 8.975.1
    * @okouai/pi-agent-runtime bumped to 1.57.4

## [11.29.3](https://github.com/okou-ai/okou/compare/cli-v11.29.2...cli-v11.29.3) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.51.0
    * @okouai/core bumped to 8.975.0
    * @okouai/pi-agent-runtime bumped to 1.57.3

## [11.29.2](https://github.com/okou-ai/okou/compare/cli-v11.29.1...cli-v11.29.2) (2026-12-16)


### Refactoring

* eliminate dead fields, passthrough wrappers, and unused branches ([#56816](https://github.com/okou-ai/okou/issues/56816)) ([85c2562](https://github.com/okou-ai/okou/commit/85c256264e7a3599d74772edf9a6018147a57ffe))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.50.2
    * @okouai/connectors bumped to 3.32.8
    * @okouai/core bumped to 8.974.2
    * @okouai/pi-agent-runtime bumped to 1.57.2

## [11.29.1](https://github.com/okou-ai/okou/compare/cli-v11.29.0...cli-v11.29.1) (2026-12-15)


### Bug Fixes

* keep agent access open and group device permissions by control and network ([#56799](https://github.com/okou-ai/okou/issues/56799)) ([6328047](https://github.com/okou-ai/okou/commit/6328047b6934606e4e21de715fefa8a7b9efd974))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.50.1
    * @okouai/core bumped to 8.974.1
    * @okouai/pi-agent-runtime bumped to 1.57.1

## [11.29.0](https://github.com/okou-ai/okou/compare/cli-v11.28.0...cli-v11.29.0) (2026-12-15)


### Features

* authorize peer sandbox agent pipes with chat-event:write ([#56798](https://github.com/okou-ai/okou/issues/56798)) ([81f42cd](https://github.com/okou-ai/okou/commit/81f42cdb262495f9d6a9a4407d65d900a5ff897a))
* **cli:** support pi delegation and subagent results over svc:agent ([#56795](https://github.com/okou-ai/okou/issues/56795)) ([75984c5](https://github.com/okou-ai/okou/commit/75984c5fcd83257cc0f3d4f7f29d73dd6ca01620))
* report live antigravity subagents and plans in the thinking popover ([#56804](https://github.com/okou-ai/okou/issues/56804)) ([bc5b776](https://github.com/okou-ai/okou/commit/bc5b7767da92065f5df532352dc8c1069edc462d))
* report live claude code subagents and plans in the thinking popover ([#56773](https://github.com/okou-ai/okou/issues/56773)) ([5d7bb6e](https://github.com/okou-ai/okou/commit/5d7bb6e079cf4734fbad15c15b6bfaa69595a78f))


### Refactoring

* eliminate dead parameters, branches, and unused metadata fields across app and api ([#56812](https://github.com/okou-ai/okou/issues/56812)) ([ea16d2c](https://github.com/okou-ai/okou/commit/ea16d2c95ca88b710cc5b297a72cd83fa02b10c9))
* eliminate redundant queries, action-block fan-out and dead exports ([#56805](https://github.com/okou-ai/okou/issues/56805)) ([0f8983a](https://github.com/okou-ai/okou/commit/0f8983a3c4dbc81f7e8d33d6d87a82879045437c))
* eliminate unused sql returning projections and dead logic across api, app, and packages ([#56814](https://github.com/okou-ai/okou/issues/56814)) ([62a7c3d](https://github.com/okou-ai/okou/commit/62a7c3d8eb34a6d11b061da3fa4b965596738aca))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.50.0
    * @okouai/connectors bumped to 3.32.7
    * @okouai/core bumped to 8.974.0
    * @okouai/pi-agent-runtime bumped to 1.57.0

## [11.28.0](https://github.com/okou-ai/okou/compare/cli-v11.27.0...cli-v11.28.0) (2026-12-15)


### Features

* **cli,pi:** stream live pi subagents over svc:agent ([#56774](https://github.com/okou-ai/okou/issues/56774)) ([690417f](https://github.com/okou-ai/okou/commit/690417fa6c8285a7427c9fb068b5497a380d33f4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.49.0
    * @okouai/connectors bumped to 3.32.6
    * @okouai/core bumped to 8.973.0
    * @okouai/pi-agent-runtime bumped to 1.56.0

## [11.27.0](https://github.com/okou-ai/okou/compare/cli-v11.26.3...cli-v11.27.0) (2026-12-15)


### Features

* forward published loopback ports between active sandbox runs ([#56679](https://github.com/okou-ai/okou/issues/56679)) ([785cae6](https://github.com/okou-ai/okou/commit/785cae6a88dbb9dea4845dd3cce36f4509d1bd42))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.48.0
    * @okouai/core bumped to 8.972.0
    * @okouai/pi-agent-runtime bumped to 1.55.34

## [11.26.3](https://github.com/okou-ai/okou/compare/cli-v11.26.2...cli-v11.26.3) (2026-12-15)


### Bug Fixes

* **cli:** require next steps for web chat device and connector approvals ([#56677](https://github.com/okou-ai/okou/issues/56677)) ([416b8c3](https://github.com/okou-ai/okou/commit/416b8c3dd673898e8f66168508b20fb73cdb924f))
* remove ably history polling from webrtc tunnel setup ([#56647](https://github.com/okou-ai/okou/issues/56647)) ([232006e](https://github.com/okou-ai/okou/commit/232006e1392e60dc92f778fc45d01fa87711b18f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.47.0
    * @okouai/core bumped to 8.971.0
    * @okouai/pi-agent-runtime bumped to 1.55.33

## [11.26.2](https://github.com/okou-ai/okou/compare/cli-v11.26.1...cli-v11.26.2) (2026-12-15)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.46.0
    * @okouai/core bumped to 8.970.0
    * @okouai/pi-agent-runtime bumped to 1.55.32

## [11.26.1](https://github.com/okou-ai/okou/compare/cli-v11.26.0...cli-v11.26.1) (2026-12-15)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.45.0
    * @okouai/core bumped to 8.969.0
    * @okouai/pi-agent-runtime bumped to 1.55.31

## [11.26.0](https://github.com/okou-ai/okou/compare/cli-v11.25.5...cli-v11.26.0) (2026-12-15)


### Features

* bound appended prompts and expose run context on demand ([#56440](https://github.com/okou-ai/okou/issues/56440)) ([a237411](https://github.com/okou-ai/okou/commit/a237411e5e0071ab2ed3fd6aed53cf63d153b10a))
* probe the live sandbox and control the current run from the usage panel ([#56433](https://github.com/okou-ai/okou/issues/56433)) ([c93d337](https://github.com/okou-ai/okou/commit/c93d337cfa487d532e5887fd03c84e302f1f20b6))


### Bug Fixes

* **cli:** require a continuation prompt for web chat permission requests ([#56434](https://github.com/okou-ai/okou/issues/56434)) ([7dddc6d](https://github.com/okou-ai/okou/commit/7dddc6de24eb378accee4d236de1a2cca7867aad))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.44.0
    * @okouai/core bumped to 8.968.0
    * @okouai/pi-agent-runtime bumped to 1.55.30

## [11.25.5](https://github.com/okou-ai/okou/compare/cli-v11.25.4...cli-v11.25.5) (2026-12-15)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.43.1
    * @okouai/core bumped to 8.967.0
    * @okouai/pi-agent-runtime bumped to 1.55.29

## [11.25.4](https://github.com/okou-ai/okou/compare/cli-v11.25.3...cli-v11.25.4) (2026-12-15)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.966.0
    * @okouai/pi-agent-runtime bumped to 1.55.28

## [11.25.3](https://github.com/okou-ai/okou/compare/cli-v11.25.2...cli-v11.25.3) (2026-12-15)


### Refactoring

* remove expired deployment compatibility ([#56405](https://github.com/okou-ai/okou/issues/56405)) ([e89de76](https://github.com/okou-ai/okou/commit/e89de7640759aaa9e10f1d52e5d0b6ec8688ec07))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.43.0
    * @okouai/core bumped to 8.965.2
    * @okouai/pi-agent-runtime bumped to 1.55.27

## [11.25.2](https://github.com/okou-ai/okou/compare/cli-v11.25.1...cli-v11.25.2) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.42.1
    * @okouai/core bumped to 8.965.1
    * @okouai/pi-agent-runtime bumped to 1.55.26

## [11.25.1](https://github.com/okou-ai/okou/compare/cli-v11.25.0...cli-v11.25.1) (2026-12-14)


### Refactoring

* move run instructions into decision-specific cli help ([#56356](https://github.com/okou-ai/okou/issues/56356)) ([6eba6ef](https://github.com/okou-ai/okou/commit/6eba6ef9361ade8b8082a936d7da6cc8bb5b5487))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.42.0
    * @okouai/core bumped to 8.965.0
    * @okouai/pi-agent-runtime bumped to 1.55.25

## [11.25.0](https://github.com/okou-ai/okou/compare/cli-v11.24.0...cli-v11.25.0) (2026-12-14)


### Features

* add the culture stickerbomb website template to the picker ([#56237](https://github.com/okou-ai/okou/issues/56237)) ([6281c32](https://github.com/okou-ai/okou/commit/6281c3267425b886debcdcde1fc8c8aedc32ed18))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.41.0
    * @okouai/core bumped to 8.964.0
    * @okouai/pi-agent-runtime bumped to 1.55.24

## [11.24.0](https://github.com/okou-ai/okou/compare/cli-v11.23.1...cli-v11.24.0) (2026-12-14)


### Features

* parse and display claude model-scoped weekly subscription usage ([#56286](https://github.com/okou-ai/okou/issues/56286)) ([3101410](https://github.com/okou-ai/okou/commit/31014100a8e8974885de46bb94495c190e2034de))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.40.0
    * @okouai/core bumped to 8.963.0
    * @okouai/pi-agent-runtime bumped to 1.55.23

## [11.23.1](https://github.com/okou-ai/okou/compare/cli-v11.23.0...cli-v11.23.1) (2026-12-14)


### Refactoring

* **presentation:** remove worker scheduling from template guidance ([#56278](https://github.com/okou-ai/okou/issues/56278)) ([7eab8fc](https://github.com/okou-ai/okou/commit/7eab8fc4e84e44bad2a6984e2bc4a2992d9134c2))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.39.0
    * @okouai/core bumped to 8.962.1
    * @okouai/pi-agent-runtime bumped to 1.55.22

## [11.23.0](https://github.com/okou-ai/okou/compare/cli-v11.22.3...cli-v11.23.0) (2026-12-14)


### Features

* show workflow recap cards in chat and workflow details ([#56200](https://github.com/okou-ai/okou/issues/56200)) ([8ff091b](https://github.com/okou-ai/okou/commit/8ff091bc2a193344b141b06f4c6f679ea6aec8b5))


### Refactoring

* retire the node tunnel loopback transport ([#56235](https://github.com/okou-ai/okou/issues/56235)) ([a5b4b3f](https://github.com/okou-ai/okou/commit/a5b4b3f1e7af106a7b1d621c974162d1187d1e99))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.38.0
    * @okouai/core bumped to 8.962.0
    * @okouai/pi-agent-runtime bumped to 1.55.21

## [11.22.3](https://github.com/okou-ai/okou/compare/cli-v11.22.2...cli-v11.22.3) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.37.0
    * @okouai/core bumped to 8.961.0
    * @okouai/pi-agent-runtime bumped to 1.55.20

## [11.22.2](https://github.com/okou-ai/okou/compare/cli-v11.22.1...cli-v11.22.2) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.960.0
    * @okouai/pi-agent-runtime bumped to 1.55.19

## [11.22.1](https://github.com/okou-ai/okou/compare/cli-v11.22.0...cli-v11.22.1) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.36.0
    * @okouai/core bumped to 8.959.1
    * @okouai/pi-agent-runtime bumped to 1.55.18

## [11.22.0](https://github.com/okou-ai/okou/compare/cli-v11.21.4...cli-v11.22.0) (2026-12-14)


### Features

* batch mac access changes while enforcing individual service grants ([#56187](https://github.com/okou-ai/okou/issues/56187)) ([20081dc](https://github.com/okou-ai/okou/commit/20081dcd4b965dadbd0cfeb4237125c000637617))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.35.0
    * @okouai/core bumped to 8.959.0
    * @okouai/pi-agent-runtime bumped to 1.55.17

## [11.21.4](https://github.com/okou-ai/okou/compare/cli-v11.21.3...cli-v11.21.4) (2026-12-14)


### Bug Fixes

* restore external artifact email invitations ([#56176](https://github.com/okou-ai/okou/issues/56176)) ([415a00e](https://github.com/okou-ai/okou/commit/415a00e3e237f3305e39f127cfca5b070e79b2a1))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.34.1
    * @okouai/connectors bumped to 3.32.5
    * @okouai/core bumped to 8.958.1
    * @okouai/pi-agent-runtime bumped to 1.55.16

## [11.21.3](https://github.com/okou-ai/okou/compare/cli-v11.21.2...cli-v11.21.3) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.34.0
    * @okouai/core bumped to 8.958.0
    * @okouai/pi-agent-runtime bumped to 1.55.15

## [11.21.2](https://github.com/okou-ai/okou/compare/cli-v11.21.1...cli-v11.21.2) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.957.2
    * @okouai/pi-agent-runtime bumped to 1.55.14

## [11.21.1](https://github.com/okou-ai/okou/compare/cli-v11.21.0...cli-v11.21.1) (2026-12-13)


### Refactoring

* remove expired deployment compatibility ([#56146](https://github.com/okou-ai/okou/issues/56146)) ([d05d19f](https://github.com/okou-ai/okou/commit/d05d19f420b854cef3db8d0b7f3bef2b66f84bb0))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.33.1
    * @okouai/core bumped to 8.957.1
    * @okouai/pi-agent-runtime bumped to 1.55.13

## [11.21.0](https://github.com/okou-ai/okou/compare/cli-v11.20.0...cli-v11.21.0) (2026-12-13)


### Features

* **cli:** show remote host status, latency and sharing details ([#56102](https://github.com/okou-ai/okou/issues/56102)) ([fbcf2bb](https://github.com/okou-ai/okou/commit/fbcf2bb53b06dfd44f0a04ede12f155ff5ed24d0))
* delegate revocable service-scoped node pipes and enable webrtc in beta ([#56085](https://github.com/okou-ai/okou/issues/56085)) ([26cf15b](https://github.com/okou-ai/okou/commit/26cf15bf054c2ea904d8734c84633cf69b219382))
* unify agent access on mac desktop across chats and device settings ([#56098](https://github.com/okou-ai/okou/issues/56098)) ([228e2fa](https://github.com/okou-ai/okou/commit/228e2fa8e485ec794a726713b30bea7d373abb33))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.33.0
    * @okouai/core bumped to 8.957.0
    * @okouai/pi-agent-runtime bumped to 1.55.12

## [11.20.0](https://github.com/okou-ai/okou/compare/cli-v11.19.0...cli-v11.20.0) (2026-12-13)


### Features

* **remote:** forward tcp ports to hosts reachable from the device ([#56070](https://github.com/okou-ai/okou/issues/56070)) ([12ca6e1](https://github.com/okou-ai/okou/commit/12ca6e1862e76e67e1f77f9451fac0b1bcad2922))
* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.32.0
    * @okouai/core bumped to 8.956.0
    * @okouai/pi-agent-runtime bumped to 1.55.11

## [11.19.0](https://github.com/okou-ai/okou/compare/cli-v11.18.0...cli-v11.19.0) (2026-12-13)


### Features

* race direct webrtc node tunnels with pipe fallback ([#56059](https://github.com/okou-ai/okou/issues/56059)) ([fc92397](https://github.com/okou-ai/okou/commit/fc92397e6083c8d6df2def2ad299cdeb46b6d9e6))
* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))


### Refactoring

* **api:** retire legacy chat connector access compatibility ([#56027](https://github.com/okou-ai/okou/issues/56027)) ([1719958](https://github.com/okou-ai/okou/commit/1719958719f6ff1d9da821c8f70b943ad9249a7b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.31.0
    * @okouai/core bumped to 8.955.0
    * @okouai/pi-agent-runtime bumped to 1.55.10

## [11.18.0](https://github.com/okou-ai/okou/compare/cli-v11.17.0...cli-v11.18.0) (2026-12-13)


### Features

* manage remote computer permissions by service ([#56022](https://github.com/okou-ai/okou/issues/56022)) ([1b07bbd](https://github.com/okou-ai/okou/commit/1b07bbd92f4b16eb43c36ce31899e169fedcab6e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.30.0
    * @okouai/core bumped to 8.954.0
    * @okouai/pi-agent-runtime bumped to 1.55.9

## [11.17.0](https://github.com/okou-ai/okou/compare/cli-v11.16.1...cli-v11.17.0) (2026-12-13)


### Features

* show live output speed, 30-second history and average ttft ([#56008](https://github.com/okou-ai/okou/issues/56008)) ([6e37bab](https://github.com/okou-ai/okou/commit/6e37bab6ab4b6b6e14d57d8f7cdb5653e36c5232))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.29.0
    * @okouai/core bumped to 8.953.1
    * @okouai/pi-agent-runtime bumped to 1.55.8

## [11.16.1](https://github.com/okou-ai/okou/compare/cli-v11.16.0...cli-v11.16.1) (2026-12-13)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.28.0
    * @okouai/core bumped to 8.953.0
    * @okouai/pi-agent-runtime bumped to 1.55.7

## [11.16.0](https://github.com/okou-ai/okou/compare/cli-v11.15.0...cli-v11.16.0) (2026-12-13)


### Features

* unify desktop and standalone device hosts under okou-node ([#56002](https://github.com/okou-ai/okou/issues/56002)) ([4573129](https://github.com/okou-ai/okou/commit/457312952c85becc4e02f0fba18c29a4ca71ce48))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.27.0
    * @okouai/core bumped to 8.952.0
    * @okouai/pi-agent-runtime bumped to 1.55.6

## [11.15.0](https://github.com/okou-ai/okou/compare/cli-v11.14.2...cli-v11.15.0) (2026-12-13)


### Features

* **cli:** add on-demand workflow and remote desktop guides ([#55995](https://github.com/okou-ai/okou/issues/55995)) ([556e937](https://github.com/okou-ai/okou/commit/556e937de84a36eef0a5639cfa1649dbb4b93e49))


### Refactoring

* retire remote-devices feature switch and legacy remote auth ([#55976](https://github.com/okou-ai/okou/issues/55976)) ([bab3b29](https://github.com/okou-ai/okou/commit/bab3b293041e5f39b81201c343b428d9593a3045))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.26.3
    * @okouai/core bumped to 8.951.2
    * @okouai/pi-agent-runtime bumped to 1.55.5

## [11.14.2](https://github.com/okou-ai/okou/compare/cli-v11.14.1...cli-v11.14.2) (2026-12-13)


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.26.2
    * @okouai/connectors bumped to 3.32.4
    * @okouai/core bumped to 8.951.1
    * @okouai/pi-agent-runtime bumped to 1.55.4

## [11.14.1](https://github.com/okou-ai/okou/compare/cli-v11.14.0...cli-v11.14.1) (2026-12-13)


### Bug Fixes

* **api:** trim injected prompts and fix stale agent guidance ([#55981](https://github.com/okou-ai/okou/issues/55981)) ([5bc1fb2](https://github.com/okou-ai/okou/commit/5bc1fb204a2af84ea686ab4eb3a7de4052ebf5f8))


### Performance Improvements

* **runner:** reuse unchanged skills across framework switches ([#55975](https://github.com/okou-ai/okou/issues/55975)) ([87432f1](https://github.com/okou-ai/okou/commit/87432f1f49591f7dcd540a794e711f2302a1220b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.26.1
    * @okouai/core bumped to 8.951.0
    * @okouai/pi-agent-runtime bumped to 1.55.3

## [11.14.0](https://github.com/okou-ai/okou/compare/cli-v11.13.0...cli-v11.14.0) (2026-12-13)


### Features

* scope gateway access to registered connections and retire standalone remote hosts ([#55955](https://github.com/okou-ai/okou/issues/55955)) ([2066090](https://github.com/okou-ai/okou/commit/20660909a345b88f641fc6f0b76910e3fa99da3b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.26.0
    * @okouai/core bumped to 8.950.1
    * @okouai/pi-agent-runtime bumped to 1.55.2

## [11.13.0](https://github.com/okou-ai/okou/compare/cli-v11.12.0...cli-v11.13.0) (2026-12-12)


### Features

* show live and recent run diagnostics in chat ([#55928](https://github.com/okou-ai/okou/issues/55928)) ([0234dbf](https://github.com/okou-ai/okou/commit/0234dbf7714ba3df86578f622a44272082f96478))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.25.0
    * @okouai/core bumped to 8.950.0
    * @okouai/pi-agent-runtime bumped to 1.55.1

## [11.12.0](https://github.com/okou-ai/okou/compare/cli-v11.11.2...cli-v11.12.0) (2026-12-12)


### Features

* show live agent context in the chat sidebar ([#55886](https://github.com/okou-ai/okou/issues/55886)) ([ece73dc](https://github.com/okou-ai/okou/commit/ece73dc2a9966621a189d2638b0f6c5e357d180d))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.24.0
    * @okouai/core bumped to 8.949.0
    * @okouai/pi-agent-runtime bumped to 1.55.0

## [11.11.2](https://github.com/okou-ai/okou/compare/cli-v11.11.1...cli-v11.11.2) (2026-12-12)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.23.0
    * @okouai/core bumped to 8.948.0
    * @okouai/pi-agent-runtime bumped to 1.54.40

## [11.11.1](https://github.com/okou-ai/okou/compare/cli-v11.11.0...cli-v11.11.1) (2026-12-12)


### Bug Fixes

* restrict sandbox nodes to outbound registration ([#55839](https://github.com/okou-ai/okou/issues/55839)) ([7e9ed87](https://github.com/okou-ai/okou/commit/7e9ed875174708db3fb29499ea0940a7fc58f808))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.22.1
    * @okouai/connectors bumped to 3.32.3
    * @okouai/core bumped to 8.947.1
    * @okouai/pi-agent-runtime bumped to 1.54.39

## [11.11.0](https://github.com/okou-ai/okou/compare/cli-v11.10.2...cli-v11.11.0) (2026-12-12)


### Features

* unify node tunnels and publish sandbox services ([#55809](https://github.com/okou-ai/okou/issues/55809)) ([816fe57](https://github.com/okou-ai/okou/commit/816fe57a55e84dbe1c191de8484815197c4270d9))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.22.0
    * @okouai/core bumped to 8.947.0
    * @okouai/pi-agent-runtime bumped to 1.54.38

## [11.10.2](https://github.com/okou-ai/okou/compare/cli-v11.10.1...cli-v11.10.2) (2026-12-12)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.946.0
    * @okouai/pi-agent-runtime bumped to 1.54.37

## [11.10.1](https://github.com/okou-ai/okou/compare/cli-v11.10.0...cli-v11.10.1) (2026-12-12)


### Refactoring

* replace custom node tunnel multiplexing with yamux ([#55770](https://github.com/okou-ai/okou/issues/55770)) ([78c028b](https://github.com/okou-ai/okou/commit/78c028b6c9bc53244f9900f352a2b8b4d511d2e4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.21.1
    * @okouai/core bumped to 8.945.1
    * @okouai/pi-agent-runtime bumped to 1.54.36

## [11.10.0](https://github.com/okou-ai/okou/compare/cli-v11.9.6...cli-v11.10.0) (2026-12-12)


### Features

* add node tunnel for desktop and gateway access (node tunnel release 1) ([#55727](https://github.com/okou-ai/okou/issues/55727)) ([176b760](https://github.com/okou-ai/okou/commit/176b760605f1e22f5032b51202e9f06937d89716))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.21.0
    * @okouai/core bumped to 8.945.0
    * @okouai/pi-agent-runtime bumped to 1.54.35

## [11.9.6](https://github.com/okou-ai/okou/compare/cli-v11.9.5...cli-v11.9.6) (2026-12-11)


### Refactoring

* remove expired deployment compatibility ([#55750](https://github.com/okou-ai/okou/issues/55750)) ([9bc5a02](https://github.com/okou-ai/okou/commit/9bc5a023a8d1300f6a3692607a26f031af4d54d9))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.6
    * @okouai/core bumped to 8.944.3
    * @okouai/pi-agent-runtime bumped to 1.54.34

## [11.9.5](https://github.com/okou-ai/okou/compare/cli-v11.9.4...cli-v11.9.5) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.5
    * @okouai/core bumped to 8.944.2
    * @okouai/pi-agent-runtime bumped to 1.54.33

## [11.9.4](https://github.com/okou-ai/okou/compare/cli-v11.9.3...cli-v11.9.4) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.4
    * @okouai/core bumped to 8.944.1
    * @okouai/pi-agent-runtime bumped to 1.54.32

## [11.9.3](https://github.com/okou-ai/okou/compare/cli-v11.9.2...cli-v11.9.3) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.3
    * @okouai/core bumped to 8.944.0
    * @okouai/pi-agent-runtime bumped to 1.54.31

## [11.9.2](https://github.com/okou-ai/okou/compare/cli-v11.9.1...cli-v11.9.2) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.2
    * @okouai/core bumped to 8.943.1
    * @okouai/pi-agent-runtime bumped to 1.54.30

## [11.9.1](https://github.com/okou-ai/okou/compare/cli-v11.9.0...cli-v11.9.1) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.1
    * @okouai/core bumped to 8.943.0
    * @okouai/pi-agent-runtime bumped to 1.54.29

## [11.9.0](https://github.com/okou-ai/okou/compare/cli-v11.8.2...cli-v11.9.0) (2026-12-11)


### Features

* **computer-use:** retire legacy desktop shell and command queue (release 2) ([#55677](https://github.com/okou-ai/okou/issues/55677)) ([129060d](https://github.com/okou-ai/okou/commit/129060d1162910a8ad4bf5052f316de6637dcd2f))


### Refactoring

* remove artifact library feature switch ([#55674](https://github.com/okou-ai/okou/issues/55674)) ([a70087c](https://github.com/okou-ai/okou/commit/a70087c3ddd0f2ad126c86161ec66e9eeeeb9126))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.20.0
    * @okouai/core bumped to 8.942.0
    * @okouai/pi-agent-runtime bumped to 1.54.28

## [11.8.2](https://github.com/okou-ai/okou/compare/cli-v11.8.1...cli-v11.8.2) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.941.0
    * @okouai/pi-agent-runtime bumped to 1.54.27

## [11.8.1](https://github.com/okou-ai/okou/compare/cli-v11.8.0...cli-v11.8.1) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.940.0
    * @okouai/pi-agent-runtime bumped to 1.54.26

## [11.8.0](https://github.com/okou-ai/okou/compare/cli-v11.7.5...cli-v11.8.0) (2026-12-11)


### Features

* add remote direct pipe wake and directories over pipe (release 1) ([#55631](https://github.com/okou-ai/okou/issues/55631)) ([c15804d](https://github.com/okou-ai/okou/commit/c15804d4daf619da7422f163c9642ee9a22844ef))
* support custom connector icon uploads ([#55519](https://github.com/okou-ai/okou/issues/55519)) ([e5eb0cb](https://github.com/okou-ai/okou/commit/e5eb0cbd99fdd7acf2ba9e6f501a29e1a839971d))


### Refactoring

* remove workflow sharing roles feature switch ([#55622](https://github.com/okou-ai/okou/issues/55622)) ([813ba09](https://github.com/okou-ai/okou/commit/813ba09deb4bf4425e1a763157654b67d1b85424))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.19.0
    * @okouai/core bumped to 8.939.0
    * @okouai/pi-agent-runtime bumped to 1.54.25

## [11.7.5](https://github.com/okou-ai/okou/compare/cli-v11.7.4...cli-v11.7.5) (2026-12-11)


### Refactoring

* **app:** retire hosted download api compatibility ([#55604](https://github.com/okou-ai/okou/issues/55604)) ([f0b7800](https://github.com/okou-ai/okou/commit/f0b78002e4cafc753d9a3068b7597c6731648c16))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.18.1
    * @okouai/core bumped to 8.938.6
    * @okouai/pi-agent-runtime bumped to 1.54.24

## [11.7.4](https://github.com/okou-ai/okou/compare/cli-v11.7.3...cli-v11.7.4) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.18.0
    * @okouai/core bumped to 8.938.5
    * @okouai/pi-agent-runtime bumped to 1.54.23

## [11.7.3](https://github.com/okou-ai/okou/compare/cli-v11.7.2...cli-v11.7.3) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.17.0
    * @okouai/connectors bumped to 3.32.2
    * @okouai/core bumped to 8.938.4
    * @okouai/pi-agent-runtime bumped to 1.54.22

## [11.7.2](https://github.com/okou-ai/okou/compare/cli-v11.7.1...cli-v11.7.2) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.16.0
    * @okouai/core bumped to 8.938.3
    * @okouai/pi-agent-runtime bumped to 1.54.21

## [11.7.1](https://github.com/okou-ai/okou/compare/cli-v11.7.0...cli-v11.7.1) (2026-12-10)


### Refactoring

* **remote:** remove legacy okou pipe and dead computer-use cli paths ([#55548](https://github.com/okou-ai/okou/issues/55548)) ([ec0ce81](https://github.com/okou-ai/okou/commit/ec0ce812b34956da4dad5e995a788af49885eda6))


### Performance Improvements

* **api:** move per-turn prompt context out of system prompt ([#55444](https://github.com/okou-ai/okou/issues/55444)) ([02dcb5a](https://github.com/okou-ai/okou/commit/02dcb5afc54f6b8fa3e207fbf687a531b5cdf2a5))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.15.1
    * @okouai/core bumped to 8.938.2
    * @okouai/pi-agent-runtime bumped to 1.54.20

## [11.7.0](https://github.com/okou-ai/okou/compare/cli-v11.6.0...cli-v11.7.0) (2026-12-10)


### Features

* **desktop:** redesign logs with thread sidebar, table, and bottom detail panel ([#55516](https://github.com/okou-ai/okou/issues/55516)) ([3c56d6f](https://github.com/okou-ai/okou/commit/3c56d6f1c90b2a4a338fb93700a2f1a779fb3df6))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.15.0
    * @okouai/core bumped to 8.938.1
    * @okouai/pi-agent-runtime bumped to 1.54.19

## [11.6.0](https://github.com/okou-ai/okou/compare/cli-v11.5.0...cli-v11.6.0) (2026-12-10)


### Features

* add nano banana 3 image generation ([#55473](https://github.com/okou-ai/okou/issues/55473)) ([22f7a6c](https://github.com/okou-ai/okou/commit/22f7a6c27b20c0930d4165128dea0b9535a61a12))
* **remote:** switch prompts to okou remote, fix expired access, add --stdin ([#55499](https://github.com/okou-ai/okou/issues/55499)) ([038129c](https://github.com/okou-ai/okou/commit/038129cb0e535fd0cdafb14b59bacaca9028dbce))


### Refactoring

* **browser:** retire the legacy agent cdp proxy ([#55506](https://github.com/okou-ai/okou/issues/55506)) ([e46fa2f](https://github.com/okou-ai/okou/commit/e46fa2fb49b84bd0fb14638ea9e460af8e981316))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.14.0
    * @okouai/core bumped to 8.938.0
    * @okouai/pi-agent-runtime bumped to 1.54.18

## [11.5.0](https://github.com/okou-ai/okou/compare/cli-v11.4.3...cli-v11.5.0) (2026-12-10)


### Features

* **remote:** unify exec, upload, download, and pipe over okou pipe ([#55431](https://github.com/okou-ai/okou/issues/55431)) ([8fc8676](https://github.com/okou-ai/okou/commit/8fc8676bf5072796e72b8b496a3aa2cbe13c4d91))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.937.0
    * @okouai/pi-agent-runtime bumped to 1.54.17

## [11.4.3](https://github.com/okou-ai/okou/compare/cli-v11.4.2...cli-v11.4.3) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.13.2
    * @okouai/connectors bumped to 3.32.1
    * @okouai/core bumped to 8.936.1
    * @okouai/pi-agent-runtime bumped to 1.54.16

## [11.4.2](https://github.com/okou-ai/okou/compare/cli-v11.4.1...cli-v11.4.2) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.13.1
    * @okouai/core bumped to 8.936.0
    * @okouai/pi-agent-runtime bumped to 1.54.15

## [11.4.1](https://github.com/okou-ai/okou/compare/cli-v11.4.0...cli-v11.4.1) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.13.0
    * @okouai/core bumped to 8.935.0
    * @okouai/pi-agent-runtime bumped to 1.54.14

## [11.4.0](https://github.com/okou-ai/okou/compare/cli-v11.3.7...cli-v11.4.0) (2026-12-10)


### Features

* **cli:** attach managed browsers through runner rpc ([#55413](https://github.com/okou-ai/okou/issues/55413)) ([485c9f4](https://github.com/okou-ai/okou/commit/485c9f4b3dd9c293f62e9b257235a55f5e130db1))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.12.0
    * @okouai/connectors bumped to 3.32.0
    * @okouai/core bumped to 8.934.0
    * @okouai/pi-agent-runtime bumped to 1.54.13

## [11.3.7](https://github.com/okou-ai/okou/compare/cli-v11.3.6...cli-v11.3.7) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.11.0
    * @okouai/core bumped to 8.933.0
    * @okouai/pi-agent-runtime bumped to 1.54.12

## [11.3.6](https://github.com/okou-ai/okou/compare/cli-v11.3.5...cli-v11.3.6) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.932.4
    * @okouai/pi-agent-runtime bumped to 1.54.11

## [11.3.5](https://github.com/okou-ai/okou/compare/cli-v11.3.4...cli-v11.3.5) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.10.0
    * @okouai/core bumped to 8.932.3
    * @okouai/pi-agent-runtime bumped to 1.54.10

## [11.3.4](https://github.com/okou-ai/okou/compare/cli-v11.3.3...cli-v11.3.4) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.9.0
    * @okouai/core bumped to 8.932.2
    * @okouai/pi-agent-runtime bumped to 1.54.9

## [11.3.3](https://github.com/okou-ai/okou/compare/cli-v11.3.2...cli-v11.3.3) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.8.0
    * @okouai/core bumped to 8.932.1
    * @okouai/pi-agent-runtime bumped to 1.54.8

## [11.3.2](https://github.com/okou-ai/okou/compare/cli-v11.3.1...cli-v11.3.2) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.7.0
    * @okouai/core bumped to 8.932.0
    * @okouai/pi-agent-runtime bumped to 1.54.7

## [11.3.1](https://github.com/okou-ai/okou/compare/cli-v11.3.0...cli-v11.3.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.6.0
    * @okouai/core bumped to 8.931.0
    * @okouai/pi-agent-runtime bumped to 1.54.6

## [11.3.0](https://github.com/okou-ai/okou/compare/cli-v11.2.4...cli-v11.3.0) (2026-12-09)


### Features

* add owner-managed workflow access ([#55283](https://github.com/okou-ai/okou/issues/55283)) ([2560d54](https://github.com/okou-ai/okou/commit/2560d54fd4cb9a13aa134bdcedca6c4dd781fd35))
* **desktop:** raise shell session limit with idle lru eviction ([#55309](https://github.com/okou-ai/okou/issues/55309)) ([2cca4e9](https://github.com/okou-ai/okou/commit/2cca4e99dff19ef0dc283a383cc9874515f5aaef))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.5.0
    * @okouai/core bumped to 8.930.0
    * @okouai/pi-agent-runtime bumped to 1.54.5

## [11.2.4](https://github.com/okou-ai/okou/compare/cli-v11.2.3...cli-v11.2.4) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.4.3
    * @okouai/core bumped to 8.929.2
    * @okouai/pi-agent-runtime bumped to 1.54.4

## [11.2.3](https://github.com/okou-ai/okou/compare/cli-v11.2.2...cli-v11.2.3) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.4.2
    * @okouai/core bumped to 8.929.1
    * @okouai/pi-agent-runtime bumped to 1.54.3

## [11.2.2](https://github.com/okou-ai/okou/compare/cli-v11.2.1...cli-v11.2.2) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.929.0
    * @okouai/pi-agent-runtime bumped to 1.54.2

## [11.2.1](https://github.com/okou-ai/okou/compare/cli-v11.2.0...cli-v11.2.1) (2026-12-09)


### Bug Fixes

* **mail:** load batch email cards from one stored batch read ([#55217](https://github.com/okou-ai/okou/issues/55217)) ([2a6070a](https://github.com/okou-ai/okou/commit/2a6070a5d804713c7640a4348c06384915e6e483))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.4.1
    * @okouai/core bumped to 8.928.1
    * @okouai/pi-agent-runtime bumped to 1.54.1

## [11.2.0](https://github.com/okou-ai/okou/compare/cli-v11.1.1...cli-v11.2.0) (2026-12-09)


### Features

* rename built-in auto model display name to okou ([#55180](https://github.com/okou-ai/okou/issues/55180)) ([097c6b3](https://github.com/okou-ai/okou/commit/097c6b3e21c8e5ea6f7f77778c21dcd83f0463a4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.4.0
    * @okouai/connectors bumped to 3.31.0
    * @okouai/core bumped to 8.928.0
    * @okouai/pi-agent-runtime bumped to 1.54.0

## [11.1.1](https://github.com/okou-ai/okou/compare/cli-v11.1.0...cli-v11.1.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.3.0
    * @okouai/core bumped to 8.927.1
    * @okouai/pi-agent-runtime bumped to 1.53.27

## [11.1.0](https://github.com/okou-ai/okou/compare/cli-v11.0.1...cli-v11.1.0) (2026-12-09)


### Features

* **chat:** store workspace in thread meta and retire legacy remote toggles ([#55164](https://github.com/okou-ai/okou/issues/55164)) ([a0aad8b](https://github.com/okou-ai/okou/commit/a0aad8bf2ec24eee4b588f48156ccf78726e13cc))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.2.0
    * @okouai/core bumped to 8.927.0
    * @okouai/pi-agent-runtime bumped to 1.53.26

## [11.0.1](https://github.com/okou-ai/okou/compare/cli-v11.0.0...cli-v11.0.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.1.0
    * @okouai/core bumped to 8.926.4
    * @okouai/pi-agent-runtime bumped to 1.53.25

## [11.0.0](https://github.com/okou-ai/okou/compare/cli-v10.64.3...cli-v11.0.0) (2026-12-09)


### ⚠ BREAKING CHANGES

* **gateway:** Existing `okou-gateway` logins must upgrade and re-run `okou-gateway login` to enroll a per-host credential. `POST /api/computer-use/shell/pipes` and `pipe-worker` require v3 role- and port-bound grants (`port`, `clientSig`, `hostSig`) with a 1-hour maximum lifetime, and `pipe-host` reads the signed URL from stdin instead of argv.

### Features

* **gateway:** enforce per-host credentials, active revocation, and hardened pipe grants ([#55135](https://github.com/okou-ai/okou/issues/55135)) ([4cbd34e](https://github.com/okou-ai/okou/commit/4cbd34edb99ea62e0badc0d681244dc0a52c4c6e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.0.0
    * @okouai/core bumped to 8.926.3
    * @okouai/pi-agent-runtime bumped to 1.53.24

## [10.64.3](https://github.com/okou-ai/okou/compare/cli-v10.64.2...cli-v10.64.3) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.181.2
    * @okouai/core bumped to 8.926.2
    * @okouai/pi-agent-runtime bumped to 1.53.23

## [10.64.2](https://github.com/okou-ai/okou/compare/cli-v10.64.1...cli-v10.64.2) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.181.1
    * @okouai/core bumped to 8.926.1
    * @okouai/pi-agent-runtime bumped to 1.53.22

## [10.64.1](https://github.com/okou-ai/okou/compare/cli-v10.64.0...cli-v10.64.1) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.181.0
    * @okouai/core bumped to 8.926.0
    * @okouai/pi-agent-runtime bumped to 1.53.21

## [10.64.0](https://github.com/okou-ai/okou/compare/cli-v10.63.8...cli-v10.64.0) (2026-12-08)


### Features

* add okou-gateway device host for linux and macos ([#55073](https://github.com/okou-ai/okou/issues/55073)) ([d0aa00b](https://github.com/okou-ai/okou/commit/d0aa00b012b53e26f9f98652c16e271785f6f38f))
* **pipe-worker:** add subject-bound grants and observability summary logs ([#55100](https://github.com/okou-ai/okou/issues/55100)) ([b8e855f](https://github.com/okou-ai/okou/commit/b8e855f9d502f189e42db023d7cf5e817ad7b50b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.180.0
    * @okouai/core bumped to 8.925.2
    * @okouai/pi-agent-runtime bumped to 1.53.20

## [10.63.8](https://github.com/okou-ai/okou/compare/cli-v10.63.7...cli-v10.63.8) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.925.1
    * @okouai/pi-agent-runtime bumped to 1.53.19

## [10.63.7](https://github.com/okou-ai/okou/compare/cli-v10.63.6...cli-v10.63.7) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.925.0
    * @okouai/pi-agent-runtime bumped to 1.53.18

## [10.63.6](https://github.com/okou-ai/okou/compare/cli-v10.63.5...cli-v10.63.6) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.179.0
    * @okouai/core bumped to 8.924.0
    * @okouai/pi-agent-runtime bumped to 1.53.17

## [10.63.5](https://github.com/okou-ai/okou/compare/cli-v10.63.4...cli-v10.63.5) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.178.0
    * @okouai/core bumped to 8.923.1
    * @okouai/pi-agent-runtime bumped to 1.53.16

## [10.63.4](https://github.com/okou-ai/okou/compare/cli-v10.63.3...cli-v10.63.4) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.923.0
    * @okouai/pi-agent-runtime bumped to 1.53.15

## [10.63.3](https://github.com/okou-ai/okou/compare/cli-v10.63.2...cli-v10.63.3) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.177.0
    * @okouai/core bumped to 8.922.6
    * @okouai/pi-agent-runtime bumped to 1.53.14

## [10.63.2](https://github.com/okou-ai/okou/compare/cli-v10.63.1...cli-v10.63.2) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.176.1
    * @okouai/core bumped to 8.922.5
    * @okouai/pi-agent-runtime bumped to 1.53.13

## [10.63.1](https://github.com/okou-ai/okou/compare/cli-v10.63.0...cli-v10.63.1) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.176.0
    * @okouai/core bumped to 8.922.4
    * @okouai/pi-agent-runtime bumped to 1.53.12

## [10.63.0](https://github.com/okou-ai/okou/compare/cli-v10.62.1...cli-v10.63.0) (2026-12-08)


### Features

* **chat-events:** add v9 expand columns, retire followup writes, and backfill cron ([#54953](https://github.com/okou-ai/okou/issues/54953)) ([7bed221](https://github.com/okou-ai/okou/commit/7bed2219c7836ac8d7080307cb9eb3c5fe0288ce))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.175.0
    * @okouai/core bumped to 8.922.3
    * @okouai/pi-agent-runtime bumped to 1.53.11

## [10.62.1](https://github.com/okou-ai/okou/compare/cli-v10.62.0...cli-v10.62.1) (2026-12-07)


### Bug Fixes

* persist mcp form continuations across runs ([#54906](https://github.com/okou-ai/okou/issues/54906)) ([19cffc5](https://github.com/okou-ai/okou/commit/19cffc5f7b16d44012a396671140213eda984d98))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.174.0
    * @okouai/core bumped to 8.922.2
    * @okouai/pi-agent-runtime bumped to 1.53.10

## [10.62.0](https://github.com/okou-ai/okou/compare/cli-v10.61.0...cli-v10.62.0) (2026-12-07)


### Features

* **desktop:** replace computer-use-helper with bundled agent-desktop ([#54880](https://github.com/okou-ai/okou/issues/54880)) ([c36df66](https://github.com/okou-ai/okou/commit/c36df66dca9a20be7296e9d9c13779b3e26e7710))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.173.0
    * @okouai/core bumped to 8.922.1
    * @okouai/pi-agent-runtime bumped to 1.53.9

## [10.61.0](https://github.com/okou-ai/okou/compare/cli-v10.60.0...cli-v10.61.0) (2026-12-07)


### Features

* load batch email reviews on scroll and send across the full selection ([#54859](https://github.com/okou-ai/okou/issues/54859)) ([a976317](https://github.com/okou-ai/okou/commit/a976317b56120152002c329fc0722b9e1b63400e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.172.1
    * @okouai/core bumped to 8.922.0
    * @okouai/pi-agent-runtime bumped to 1.53.8

## [10.60.0](https://github.com/okou-ai/okou/compare/cli-v10.59.1...cli-v10.60.0) (2026-12-07)


### Features

* persist antigravity plan_type and align framework telemetry, dns pre-warm, and cli help ([#54828](https://github.com/okou-ai/okou/issues/54828)) ([c3c0d07](https://github.com/okou-ai/okou/commit/c3c0d07a27ba866fec3b5359de2c7e94974bbd58))
* support mcp form elicitation via url-backed chat cards and standalone pages ([#54798](https://github.com/okou-ai/okou/issues/54798)) ([11f534f](https://github.com/okou-ai/okou/commit/11f534fce8f0982b61805f40881248028ff4d2a4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.172.0
    * @okouai/core bumped to 8.921.0
    * @okouai/pi-agent-runtime bumped to 1.53.7

## [10.59.1](https://github.com/okou-ai/okou/compare/cli-v10.59.0...cli-v10.59.1) (2026-12-07)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.171.1
    * @okouai/core bumped to 8.920.0
    * @okouai/pi-agent-runtime bumped to 1.53.6

## [10.59.0](https://github.com/okou-ai/okou/compare/cli-v10.58.0...cli-v10.59.0) (2026-12-07)


### Features

* authenticate okou pipe relay connections ([#54822](https://github.com/okou-ai/okou/issues/54822)) ([c08a62a](https://github.com/okou-ai/okou/commit/c08a62a1c0952f5620b912dab0015fe57be7b905))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.171.0
    * @okouai/core bumped to 8.919.0
    * @okouai/pi-agent-runtime bumped to 1.53.5

## [10.58.0](https://github.com/okou-ai/okou/compare/cli-v10.57.3...cli-v10.58.0) (2026-12-07)


### Features

* roll out desktop shell and remove its local toggle ([#54806](https://github.com/okou-ai/okou/issues/54806)) ([67b5502](https://github.com/okou-ai/okou/commit/67b55029ef9e88240a0f81b9473beb23fe8e2593))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.170.4
    * @okouai/core bumped to 8.918.0
    * @okouai/pi-agent-runtime bumped to 1.53.4

## [10.57.3](https://github.com/okou-ai/okou/compare/cli-v10.57.2...cli-v10.57.3) (2026-12-07)


### Refactoring

* retire legacy antigravity dedicated-worker paths and ci env ([#54791](https://github.com/okou-ai/okou/issues/54791)) ([212502b](https://github.com/okou-ai/okou/commit/212502bbc38294a6df38af11afb9ed3d17d6145d))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.170.3
    * @okouai/core bumped to 8.917.3
    * @okouai/pi-agent-runtime bumped to 1.53.3

## [10.57.2](https://github.com/okou-ai/okou/compare/cli-v10.57.1...cli-v10.57.2) (2026-12-07)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.170.2
    * @okouai/core bumped to 8.917.2
    * @okouai/pi-agent-runtime bumped to 1.53.2

## [10.57.1](https://github.com/okou-ai/okou/compare/cli-v10.57.0...cli-v10.57.1) (2026-12-07)


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.170.1
    * @okouai/core bumped to 8.917.1
    * @okouai/pi-agent-runtime bumped to 1.53.1

## [10.57.0](https://github.com/okou-ai/okou/compare/cli-v10.56.8...cli-v10.57.0) (2026-12-07)


### Features

* **cli:** add okou pipe tcp tunnel to desktop computers ([#54696](https://github.com/okou-ai/okou/issues/54696)) ([b0a3f5d](https://github.com/okou-ai/okou/commit/b0a3f5d72d2a0487e23e2d18cf4c96ed712978e8))

## [10.56.8](https://github.com/okou-ai/okou/compare/cli-v10.56.7...cli-v10.56.8) (2026-12-07)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.170.0
    * @okouai/core bumped to 8.917.0
    * @okouai/pi-agent-runtime bumped to 1.53.0

## [10.56.7](https://github.com/okou-ai/okou/compare/cli-v10.56.6...cli-v10.56.7) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.169.1
    * @okouai/core bumped to 8.916.3
    * @okouai/pi-agent-runtime bumped to 1.52.173

## [10.56.6](https://github.com/okou-ai/okou/compare/cli-v10.56.5...cli-v10.56.6) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.169.0
    * @okouai/connectors bumped to 3.30.3
    * @okouai/core bumped to 8.916.2
    * @okouai/pi-agent-runtime bumped to 1.52.172

## [10.56.5](https://github.com/okou-ai/okou/compare/cli-v10.56.4...cli-v10.56.5) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.168.0
    * @okouai/core bumped to 8.916.1
    * @okouai/pi-agent-runtime bumped to 1.52.171

## [10.56.4](https://github.com/okou-ai/okou/compare/cli-v10.56.3...cli-v10.56.4) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.167.3
    * @okouai/core bumped to 8.916.0
    * @okouai/pi-agent-runtime bumped to 1.52.170

## [10.56.3](https://github.com/okou-ai/okou/compare/cli-v10.56.2...cli-v10.56.3) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.167.2
    * @okouai/core bumped to 8.915.6
    * @okouai/pi-agent-runtime bumped to 1.52.169

## [10.56.2](https://github.com/okou-ai/okou/compare/cli-v10.56.1...cli-v10.56.2) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.167.1
    * @okouai/core bumped to 8.915.5
    * @okouai/pi-agent-runtime bumped to 1.52.168

## [10.56.1](https://github.com/okou-ai/okou/compare/cli-v10.56.0...cli-v10.56.1) (2026-12-05)


### Documentation

* include antigravity in local agent session search guidance ([#54394](https://github.com/okou-ai/okou/issues/54394)) ([35ac90d](https://github.com/okou-ai/okou/commit/35ac90da5998af1d4f5e1b0ff667f811db32aafd))

## [10.56.0](https://github.com/okou-ai/okou/compare/cli-v10.55.11...cli-v10.56.0) (2026-12-05)


### Features

* **antigravity:** surface personal memory under dedicated mount ([#54335](https://github.com/okou-ai/okou/issues/54335)) ([c5af491](https://github.com/okou-ai/okou/commit/c5af4911be7c45410afe064f6d1a85696fb9d6c3))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.167.0
    * @okouai/core bumped to 8.915.4
    * @okouai/pi-agent-runtime bumped to 1.52.167

## [10.55.11](https://github.com/okou-ai/okou/compare/cli-v10.55.10...cli-v10.55.11) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.166.3
    * @okouai/core bumped to 8.915.3
    * @okouai/pi-agent-runtime bumped to 1.52.166

## [10.55.10](https://github.com/okou-ai/okou/compare/cli-v10.55.9...cli-v10.55.10) (2026-12-04)


### Bug Fixes

* support google ai subscription management ([#54291](https://github.com/okou-ai/okou/issues/54291)) ([f45b9b1](https://github.com/okou-ai/okou/commit/f45b9b1421236996c818fd71c5cc3aa491c42d8e))


### Performance Improvements

* **models:** unify startup model endpoints into get /api/v2/models ([#54280](https://github.com/okou-ai/okou/issues/54280)) ([ceaa263](https://github.com/okou-ai/okou/commit/ceaa263c5acec9ce1d5f8b8c675e1db0c04bfc10))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.166.2
    * @okouai/connectors bumped to 3.30.2
    * @okouai/core bumped to 8.915.2
    * @okouai/pi-agent-runtime bumped to 1.52.165

## [10.55.9](https://github.com/okou-ai/okou/compare/cli-v10.55.8...cli-v10.55.9) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.166.1
    * @okouai/core bumped to 8.915.1
    * @okouai/pi-agent-runtime bumped to 1.52.164

## [10.55.8](https://github.com/okou-ai/okou/compare/cli-v10.55.7...cli-v10.55.8) (2026-12-04)


### Performance Improvements

* **feature-switches:** add lightweight enabled and lab endpoints ([#54220](https://github.com/okou-ai/okou/issues/54220)) ([3e59279](https://github.com/okou-ai/okou/commit/3e5927993ef855b3f721b1c3822b115ba6faaa5f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.166.0
    * @okouai/core bumped to 8.915.0
    * @okouai/pi-agent-runtime bumped to 1.52.163

## [10.55.7](https://github.com/okou-ai/okou/compare/cli-v10.55.6...cli-v10.55.7) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.914.0
    * @okouai/pi-agent-runtime bumped to 1.52.162

## [10.55.6](https://github.com/okou-ai/okou/compare/cli-v10.55.5...cli-v10.55.6) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.165.3
    * @okouai/connectors bumped to 3.30.1
    * @okouai/core bumped to 8.913.0
    * @okouai/pi-agent-runtime bumped to 1.52.161

## [10.55.5](https://github.com/okou-ai/okou/compare/cli-v10.55.4...cli-v10.55.5) (2026-12-04)


### Bug Fixes

* **image:** retire gpt image 1 ([#54173](https://github.com/okou-ai/okou/issues/54173)) ([5374092](https://github.com/okou-ai/okou/commit/5374092d81cbbfb287aa9fb6a31ab4e2baf3fc9f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.165.2
    * @okouai/core bumped to 8.912.1
    * @okouai/pi-agent-runtime bumped to 1.52.160

## [10.55.4](https://github.com/okou-ai/okou/compare/cli-v10.55.3...cli-v10.55.4) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.165.1
    * @okouai/core bumped to 8.912.0
    * @okouai/pi-agent-runtime bumped to 1.52.159

## [10.55.3](https://github.com/okou-ai/okou/compare/cli-v10.55.2...cli-v10.55.3) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.911.0
    * @okouai/pi-agent-runtime bumped to 1.52.158

## [10.55.2](https://github.com/okou-ai/okou/compare/cli-v10.55.1...cli-v10.55.2) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.165.0
    * @okouai/connectors bumped to 3.30.0
    * @okouai/core bumped to 8.910.1
    * @okouai/pi-agent-runtime bumped to 1.52.157

## [10.55.1](https://github.com/okou-ai/okou/compare/cli-v10.55.0...cli-v10.55.1) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.910.0
    * @okouai/pi-agent-runtime bumped to 1.52.156

## [10.55.0](https://github.com/okou-ai/okou/compare/cli-v10.54.4...cli-v10.55.0) (2026-12-04)


### Features

* enforce the free presentation slide limit in chat ([#53384](https://github.com/okou-ai/okou/issues/53384)) ([4b89df8](https://github.com/okou-ai/okou/commit/4b89df8a91d45356d61887fa2f0a82d7b9ea0908))
* **image:** add opt-in paywall and default to gpt image 2 ([#53467](https://github.com/okou-ai/okou/issues/53467)) ([1d49156](https://github.com/okou-ai/okou/commit/1d491568147e99b10cbc47b5f1849e50c4d1e8c8))
* limit free-plan built-in image generation behind a switch ([#53475](https://github.com/okou-ai/okou/issues/53475)) ([db464b7](https://github.com/okou-ai/okou/commit/db464b7b8c36a0c3772de8af3acac385033eb696))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.164.0
    * @okouai/core bumped to 8.909.0
    * @okouai/pi-agent-runtime bumped to 1.52.155

## [10.54.4](https://github.com/okou-ai/okou/compare/cli-v10.54.3...cli-v10.54.4) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.908.0
    * @okouai/pi-agent-runtime bumped to 1.52.154

## [10.54.3](https://github.com/okou-ai/okou/compare/cli-v10.54.2...cli-v10.54.3) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.163.0
    * @okouai/core bumped to 8.907.0
    * @okouai/pi-agent-runtime bumped to 1.52.153

## [10.54.2](https://github.com/okou-ai/okou/compare/cli-v10.54.1...cli-v10.54.2) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.162.0
    * @okouai/core bumped to 8.906.2
    * @okouai/pi-agent-runtime bumped to 1.52.152

## [10.54.1](https://github.com/okou-ai/okou/compare/cli-v10.54.0...cli-v10.54.1) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.161.1
    * @okouai/core bumped to 8.906.1
    * @okouai/pi-agent-runtime bumped to 1.52.151

## [10.54.0](https://github.com/okou-ai/okou/compare/cli-v10.53.3...cli-v10.54.0) (2026-12-03)


### Features

* add editor roles to artifact sharing ([#52938](https://github.com/okou-ai/okou/issues/52938)) ([f16f570](https://github.com/okou-ai/okou/commit/f16f570c9916945425775c06107b61be6f3a3623))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/pi-agent-runtime bumped to 1.52.150

## [10.53.3](https://github.com/okou-ai/okou/compare/cli-v10.53.2...cli-v10.53.3) (2026-12-03)


### Refactoring

* scope connector account access to members ([#53107](https://github.com/okou-ai/okou/issues/53107)) ([dcbeba4](https://github.com/okou-ai/okou/commit/dcbeba49e771c5a8842b3acd927b25a7a30f13a5))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.160.1
    * @okouai/core bumped to 8.905.1
    * @okouai/pi-agent-runtime bumped to 1.52.149

## [10.53.2](https://github.com/okou-ai/okou/compare/cli-v10.53.1...cli-v10.53.2) (2026-12-03)


### Bug Fixes

* preserve agentphone send rate limits and partial receipts ([#53127](https://github.com/okou-ai/okou/issues/53127)) ([984d65d](https://github.com/okou-ai/okou/commit/984d65dbc8918c96094f7da61ca30d14e4fc7931))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.160.0
    * @okouai/core bumped to 8.905.0
    * @okouai/pi-agent-runtime bumped to 1.52.148

## [10.53.1](https://github.com/okou-ai/okou/compare/cli-v10.53.0...cli-v10.53.1) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.159.0
    * @okouai/core bumped to 8.904.0
    * @okouai/pi-agent-runtime bumped to 1.52.147

## [10.53.0](https://github.com/okou-ai/okou/compare/cli-v10.52.2...cli-v10.53.0) (2026-12-02)


### Features

* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.903.0
    * @okouai/pi-agent-runtime bumped to 1.52.146

## [10.52.2](https://github.com/okou-ai/okou/compare/cli-v10.52.1...cli-v10.52.2) (2026-12-02)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.158.0
    * @okouai/core bumped to 8.902.0
    * @okouai/pi-agent-runtime bumped to 1.52.145

## [10.52.1](https://github.com/okou-ai/okou/compare/cli-v10.52.0...cli-v10.52.1) (2026-12-02)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.157.1
    * @okouai/core bumped to 8.901.0
    * @okouai/pi-agent-runtime bumped to 1.52.144

## [10.52.0](https://github.com/okou-ai/okou/compare/cli-v10.51.1...cli-v10.52.0) (2026-12-02)


### Features

* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.157.0
    * @okouai/connectors bumped to 3.29.1
    * @okouai/core bumped to 8.900.0
    * @okouai/pi-agent-runtime bumped to 1.52.143

## [10.51.1](https://github.com/okou-ai/okou/compare/cli-v10.51.0...cli-v10.51.1) (2026-12-02)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.156.1
    * @okouai/core bumped to 8.899.1
    * @okouai/pi-agent-runtime bumped to 1.52.142

## [10.51.0](https://github.com/okou-ai/okou/compare/cli-v10.50.0...cli-v10.51.0) (2026-12-02)


### Features

* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.156.0
    * @okouai/core bumped to 8.899.0
    * @okouai/pi-agent-runtime bumped to 1.52.141

## [10.50.0](https://github.com/okou-ai/okou/compare/cli-v10.49.3...cli-v10.50.0) (2026-12-02)


### Features

* authorize desktop shell through remote devices ([#52840](https://github.com/okou-ai/okou/issues/52840)) ([21263eb](https://github.com/okou-ai/okou/commit/21263eb4ddcf856b6b35cc06f4c58a61c35be922))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.155.0
    * @okouai/core bumped to 8.898.0
    * @okouai/pi-agent-runtime bumped to 1.52.140

## [10.49.3](https://github.com/okou-ai/okou/compare/cli-v10.49.2...cli-v10.49.3) (2026-12-02)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.154.2
    * @okouai/core bumped to 8.897.2
    * @okouai/pi-agent-runtime bumped to 1.52.139

## [10.49.2](https://github.com/okou-ai/okou/compare/cli-v10.49.1...cli-v10.49.2) (2026-12-02)


### Bug Fixes

* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.154.1
    * @okouai/core bumped to 8.897.1
    * @okouai/pi-agent-runtime bumped to 1.52.138

## [10.49.1](https://github.com/okou-ai/okou/compare/cli-v10.49.0...cli-v10.49.1) (2026-12-02)


### Refactoring

* retire legacy connector access paths ([#52528](https://github.com/okou-ai/okou/issues/52528)) ([ae6bd49](https://github.com/okou-ai/okou/commit/ae6bd49322521cc28721e7c4ece63f4527cebd44))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.154.0
    * @okouai/core bumped to 8.897.0
    * @okouai/pi-agent-runtime bumped to 1.52.137

## [10.49.0](https://github.com/okou-ai/okou/compare/cli-v10.48.5...cli-v10.49.0) (2026-12-01)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))


### Refactoring

* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.153.0
    * @okouai/core bumped to 8.896.0
    * @okouai/pi-agent-runtime bumped to 1.52.136

## [10.48.5](https://github.com/okou-ai/okou/compare/cli-v10.48.4...cli-v10.48.5) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.152.0
    * @okouai/core bumped to 8.895.1
    * @okouai/pi-agent-runtime bumped to 1.52.135

## [10.48.4](https://github.com/okou-ai/okou/compare/cli-v10.48.3...cli-v10.48.4) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.151.1
    * @okouai/core bumped to 8.895.0
    * @okouai/pi-agent-runtime bumped to 1.52.134

## [10.48.3](https://github.com/okou-ai/okou/compare/cli-v10.48.2...cli-v10.48.3) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.151.0
    * @okouai/core bumped to 8.894.0
    * @okouai/pi-agent-runtime bumped to 1.52.133

## [10.48.2](https://github.com/okou-ai/okou/compare/cli-v10.48.1...cli-v10.48.2) (2026-12-01)


### Refactoring

* **connectors:** finish cloudflare access switch cleanup ([#52330](https://github.com/okou-ai/okou/issues/52330)) ([63cdb84](https://github.com/okou-ai/okou/commit/63cdb84069ba1c931b31fcdda7c5ba9e5d9cf79b))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.150.0
    * @okouai/core bumped to 8.893.1
    * @okouai/pi-agent-runtime bumped to 1.52.132

## [10.48.1](https://github.com/okou-ai/okou/compare/cli-v10.48.0...cli-v10.48.1) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.149.4
    * @okouai/core bumped to 8.893.0
    * @okouai/pi-agent-runtime bumped to 1.52.131

## [10.48.0](https://github.com/okou-ai/okou/compare/cli-v10.47.16...cli-v10.48.0) (2026-12-01)


### Features

* **platform:** unify remote access management in connectors ([#52113](https://github.com/okou-ai/okou/issues/52113)) ([0e717f0](https://github.com/okou-ai/okou/commit/0e717f0faf3c837ec0d8df5a2057ffcb0a5f3052))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.149.3
    * @okouai/core bumped to 8.892.6
    * @okouai/pi-agent-runtime bumped to 1.52.130

## [10.47.16](https://github.com/okou-ai/okou/compare/cli-v10.47.15...cli-v10.47.16) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.149.2
    * @okouai/core bumped to 8.892.5
    * @okouai/pi-agent-runtime bumped to 1.52.129

## [10.47.15](https://github.com/okou-ai/okou/compare/cli-v10.47.14...cli-v10.47.15) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.892.4
    * @okouai/pi-agent-runtime bumped to 1.52.128

## [10.47.14](https://github.com/okou-ai/okou/compare/cli-v10.47.13...cli-v10.47.14) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.149.1
    * @okouai/core bumped to 8.892.3
    * @okouai/pi-agent-runtime bumped to 1.52.127

## [10.47.13](https://github.com/okou-ai/okou/compare/cli-v10.47.12...cli-v10.47.13) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.149.0
    * @okouai/core bumped to 8.892.2
    * @okouai/pi-agent-runtime bumped to 1.52.126
