# Native tool runtime (arm64-v8a only)

Runtime binaries are repackaged from Termux aarch64 packages (as of 2026-12-23):

- Git 2.56.1-2 (`libnative_git.so`, `libnative_git_remote_http.so`, sh helpers)
- Python 3.14.11 (`libnative_python.so`, stdlib + native extensions)
  - Standard networking: `_socket`, `_ssl`, `select`, `ssl`, `asyncio`, `urllib`,
    `http.client`, `http.server`, `smtplib`, `ftplib`, etc.
  - Native extensions / Termux packages: Pillow 13.0.0, lxml 6.2.1, NumPy 2.5.5,
    cryptography 51.0.1, cffi 2.0.0, bcrypt 5.1.0, PyNaCl 1.6.2 (OpenSSL/libffi/libsodium deps in
    `libnative_dep_*.so`)
  - pure-Python packages in `python_runtime.zip`: pip 26.3.1, ImageIO 2.39.0,
    imageio-ffmpeg 0.8.2 (configured to use the bundled ffmpeg), python-docx/docxtpl/
    docxcompose/mammoth, openpyxl/xlsxwriter/xlrd/xlwt, python-pptx, odfpy,
    pypdf, reportlab, markdown; plus network libraries: requests 2.34.2 (+ urllib3,
    certifi, idna, charset-normalizer, PySocks), httpx 0.29.0 (+ httpcore, h11,
    anyio, sniffio, h2, hpack, hyperframe), websockets 17.4, websocket-client 1.9.2,
    paramiko 5.1.0 (+ invoke 3.0.3), asyncssh 2.25.0, scp 0.16.2, pycparser 2.23
- FFmpeg / FFprobe 9.1 (`libnative_ffmpeg.so`, `libnative_ffprobe.so`, all
  required ELF dependencies in `libnative_dep_*.so`)
- CA bundle: Termux `ca-certificates` `etc/tls/cert.pem`

`python_exec` gets `ffmpeg`/`ffprobe` via symlinks in
`files/native-runtime/python-bin` (not the Git bin directory), and the
environment sets `IMAGEIO_FFMPEG_EXE`, `WMOBILE_FFMPEG_EXE` and
`WMOBILE_FFPROBE_EXE`. The bundled Python module `video_tools.py` provides
`probe`, `extract_frames`, `grid_images`, `contact_sheet`, `images_to_video` /
`compose_frames_to_video`, `trim` and `concat`.

Network support: standard `_socket`/`_ssl`/`select`/`asyncio` and third-party
HTTP/WebSocket/SSH libraries (see list above). HTTPS uses the bundled
`cacert.pem` via `SSL_CERT_FILE`/`REQUESTS_CA_BUNDLE`/`CURL_CA_BUNDLE`;
`OPENSSL_MODULES` points at the bundled OpenSSL legacy provider (`legacy.so`).
`_cffi_backend` for cffi 2.0.0 is cross-compiled from upstream source with the
Android NDK against the Termux Python 3.14 headers/libffi (Termux's current
Python 3.14 packages do not ship a separate cffi package); `cryptography` and
`PyNaCl` native modules come from the Termux packages above.

All executables/libraries are placed in
`app/src/main/jniLibs/arm64-v8a/` as `lib*.so` so Android extracts them into
the read-only `nativeLibraryDir` (Android 10+ W^X policy). Runtime dependency
names and RUNPATH are rewritten with `patchelf`; the original Termux shell path
in Git is patched to `/system/bin/sh`.

`native_launcher.c` supervises each native tool process:

```
cc = $ANDROID_HOME/ndk/<version>/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang
$cc -O2 -fPIE -pie -Wl,-z,max-page-size=16384 -o app/src/main/jniLibs/arm64-v8a/libnative_launcher.so native_launcher.c
```

It creates a new session/process group, installs a parent-death signal, and
kills the whole process group when terminated.

`git_askpass.c` is compiled to `libnative_git_askpass.so` and used as
`GIT_ASKPASS` for HTTPS credentials supplied by the app. It matches the prompt
URL's exact scheme/host/port against a short-lived private credentials file
passed via `WMOBILE_GIT_ASKPASS_FILE`:

```
cc = $ANDROID_HOME/ndk/<version>/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang
$cc -O2 -fPIE -pie -Wl,-z,max-page-size=16384 -o app/src/main/jniLibs/arm64-v8a/libnative_git_askpass.so git_askpass.c
```

The runtime version marker is stored in `NativeRuntime.RUNTIME_VERSION`;
bump it whenever `python_runtime.zip`, `pyext_manifest.json`,
`deps_manifest.json` or the bundled Python helper scripts change so installed
devices re-extract the runtime on app update.

Symbolic links under `files/native-runtime` use absolute targets in
`nativeLibraryDir`, whose `/data/app/~~<hash>/.../lib/arm64` path changes on
every app update. `NativeRuntime` re-reads the manifests and repairs any
missing or stale links against the current `nativeLibraryDir` on first use in
each process, so Python extensions and Git helpers keep working after an
in-place upgrade without clearing app data or re-extracting the runtime.
