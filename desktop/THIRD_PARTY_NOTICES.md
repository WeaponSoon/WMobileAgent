# Third-Party Notices — WMobileAgent for macOS

This desktop application uses the following third-party components:

- **Playwright for Java** (`com.microsoft.playwright:playwright` 1.66.1) — Apache License 2.0
  - Includes the Playwright driver package and Node.js runtime binaries (Node.js is distributed under the MIT License and other licenses included in the driver bundle).
- **Chromium / Chrome Headless Shell** (installed separately by the user via Playwright) — BSD-style and other open-source licenses; see the `LICENSE`/credits files distributed with the browser in `~/Library/Caches/ms-playwright`.
- **Kotlin**, **Kotlin Coroutines**, **kotlinx.serialization** — Apache License 2.0
- **JetBrains Compose Multiplatform** — Apache License 2.0
- **OkHttp / OkHttp SSE** — Apache License 2.0
- **jsoup** — MIT License
- **CommonMark** and GFM extensions (tables, strikethrough, autolink) — BSD 2-Clause License
- **Java / OpenJDK runtime** (bundled in packaged app images) — GPLv2 with Classpath Exception

Additional transitive dependencies are included under their respective licenses in the packaged application's runtime image.
