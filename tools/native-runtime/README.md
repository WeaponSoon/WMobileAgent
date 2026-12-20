# Native tool runtime (arm64-v8a only)

Runtime binaries are repackaged from Termux aarch64 packages (as of 2026-12-21):

- Git 2.56.1-2 (`libnative_git.so`, `libnative_git_remote_http.so`, sh helpers)
- Python 3.14.11 (`libnative_python.so`, stdlib + native extensions, Pillow 13.0.0, lxml 6.2.1)
- CA bundle: Termux `ca-certificates` `etc/tls/cert.pem`

All executables/libraries are placed in `app/src/main/jniLibs/arm64-v8a/` as
`lib*.so` so Android extracts them into the read-only `nativeLibraryDir`
(Android 10+ W^X policy). Runtime dependency names and RUNPATH are rewritten
with `patchelf`; the original Termux shell path in Git is patched to
`/system/bin/sh`.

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
