# LindaAI — third-party license and attribution inventory

Source audited: `LindaAI(1).zip` (22 November 2026), including `app/build.gradle.kts`, `gradle/libs.versions.toml`, assets and Kotlin code. This document records directly declared dependencies and **confirmed published metadata for selected transitive dependencies**. It does **not** claim a complete Gradle-resolved dependency tree or full binary-level license clearance.

## Android runtime — direct dependencies

| Component | Declared version | Published license | Project / attribution |
|---|---|---|---|
| Vosk Android (`com.alphacephei:vosk-android`) | 0.3.75 | Apache-2.0 | Alpha Cephei Inc; https://github.com/alphacep/vosk-api |
| OkHttp (`com.squareup.okhttp3:okhttp`) | 4.12.0 | Apache-2.0 | Square; https://github.com/square/okhttp |
| AndroidX Core KTX | 1.19.0 | Apache-2.0 | Google / Android Open Source Project; https://github.com/androidx/androidx |
| AndroidX Lifecycle Runtime KTX | 2.11.0 | Apache-2.0 | Google / Android Open Source Project |
| AndroidX Activity Compose | 1.13.0 | Apache-2.0 | Google / Android Open Source Project |
| AndroidX Compose UI / Graphics / Material 3 / tooling preview | BOM 2024.09.00; artifact versions are BOM-selected | Apache-2.0 | Google / Android Open Source Project |
| Kotlin runtime | exact runtime version not verified from resolved tree | Apache-2.0 | JetBrains; https://github.com/JetBrains/kotlin |

## Transitive dependency metadata verified separately

| Parent component | Dependency in published Maven metadata | Published licensing / caveat |
|---|---|---|
| Vosk Android 0.3.75 | `net.java.dev.jna:jna:5.18.1` (AAR) | JNA provides an Apache-2.0 licensing option as well as LGPL alternatives. This bundle lists JNA under Apache-2.0; verify artifact-specific copyright notices before binary distribution. https://github.com/java-native-access/jna |
| OkHttp 4.12.0 | Kotlin standard-library components and Okio as specified in Maven metadata | Kotlin and Okio are Apache-2.0. **Final versions/variants selected by Gradle are not verified**. https://github.com/square/okio |

Native components inside the published Vosk Android AAR may contain Kaldi/OpenFST and other code. The publicly available artifact-level notice inventory / exact native build provenance has **not been independently confirmed**; see https://github.com/alphacep/vosk-api/issues/2072 . Do not claim complete native-code notice compliance based only on the top-level Vosk Apache-2.0 metadata.

## Test/debug-only dependencies

- JUnit 4 `4.13.2` — Eclipse Public License 1.0 (EPL-1.0): https://github.com/junit-team/junit4/blob/main/LICENSE-junit.txt . Relevant to the test dependency; not an automatically redistributed runtime component.
- AndroidX Test JUnit `1.3.0` and Espresso Core `3.7.0` — Apache-2.0.
- Compose UI Test JUnit4, Test Manifest, UI Tooling — Compose BOM selected artifact versions; Apache-2.0.
- Build-time: Android Gradle Plugin `9.1.1`, Kotlin Compose Gradle plugin `2.2.10`, Gradle Wrapper — build tools, not automatically included in the installed app runtime.

## Packaged Vosk recognition models

- `assets/model-ru`: Gradle task names `vosk-model-small-ru-0.22`, refers to published model archive hash `961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4`. Published model license Apache-2.0. This value is specified in the project configuration; it was **not independently validated against the bundled extracted folder**.
- `assets/model-en-us`: embedded README says `US English model for mobile Vosk applications` and `Copyright 2020 Alpha Cephei Inc`; `uuid` contains `vosk-small-en-us-0.15-cassandra-v1`. These match the identification of published `vosk-model-small-en-us-0.15`; published license Apache-2.0. **Exact equality with the original model archive has not been verified.**
- Official Vosk model catalog and license table: https://alphacephei.com/vosk/models
- The SHA-256 manifests in this directory are checksums **of files in the submitted snapshot**, useful for later integrity checks; they do not attest to upstream authenticity.

## Hosted services — not bundled libraries

- **Open-Meteo:** `https://api.open-meteo.com` and `https://geocoding-api.open-meteo.com`. Weather data CC BY 4.0, with attribution and license link. The free hosted API is **noncommercial only**; publishing LindaAI under Apache-2.0 does not override the hosted-service usage restrictions. https://open-meteo.com/en/terms ; https://open-meteo.com/en/license . The Open-Meteo server's AGPL code license is **not** a license of the Android app merely for calling the API.
- **OpenAI API:** used over network; not a locally redistributed OpenAI library. Service terms: https://openai.com/policies/business-terms/ . A separately installed ChatGPT app is not included in the source snapshot.

## Important remaining distinction

This document is a good-faith attribution inventory for public **source** publication, not a certified SBOM. A complete **APK binary** notice audit needs the exact Gradle-resolved artifacts and their embedded notices/native libraries. The source-only publication pack does not certify that binary audit. Do not silently reclassify unknown transitive components as Apache-2.0.
