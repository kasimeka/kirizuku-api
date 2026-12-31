# kirizuku-api

The API of [kirizuku](https://github.com/kasimeka/kirizuku), a Shizuku manager: the library apps use to call Android's
system services with shell (adb) identity, the server half that kirizuku embeds, and kish, a shell with that
identity for any terminal app.

It is a Kotlin rewrite of [Shizuku-API](https://github.com/RikkaApps/Shizuku-API). On the wire it is Shizuku: apps built
against any upstream Shizuku-API from 11 on work with kirizuku's server, and this library works with upstream Shizuku
servers from API 13 on. The source API is its own. The server runs as shell (uid 2000) or as root, never
as system, and Sui is not supported.

## Slices

Each is a Gradle module; kirizuku depends on them as `kirizuku.api:<slice>`.

- `protocol`: the wire contract. The AIDL interfaces, the transaction codes, and a typed value for every Bundle the
  two sides exchange (`AttachRequest`, `BindReply`, `PermissionDecision`, `UserServiceOptions`, ...), each parsed once
  at the edge. `moe.shizuku.api.BinderContainer` keeps its upstream name, which is part of the protocol.
- `client`: the app's side. `Shizuku` (the connection), `ShizukuPermission`, `UserServices`, `ShizukuBinderWrapper`,
  `SystemServices`, and `ShizukuManager` for the calls only the manager may make.
- `provider`: `ShizukuProvider`, the content provider the server hands its binder to. It hands binders over only to
  and from root, the shell and the app's own processes; the client attaches only a binder that is a Shizuku server's.
- `log`: the server's log. Records in kirizuku's log schema, kept in a bounded spool in the shell user's
  device-encrypted directory (`/data/user_de/0/com.android.shell/kirizuku-server.jsonl`, 256 KiB) and mirrored to
  logcat under the `kirizuku` tag. kirizuku collects them through the server. A user service's process and kirizuku's
  stub app write through it to logcat only.
- `server`: `ShizukuServer`, the Shizuku service for clients of every API from 11 on. What is particular to one server
  (its manager, where it keeps permissions, how it starts user services) is a `ServerHost` and a `UserServiceHost`
  that the embedding server implements.
- `kish`: the remote shell, both halves. It speaks upstream rish's transactions, so old rish clients still work. Its
  natives, `libkish.so`, are Rust (`kish/src/main/rust`).

The `log` slice also holds kirizuku's shared Rust logger (`log/src/main/rust`), which `kish` and kirizuku's starter
write their records with.

## Using the client

```kotlin
// In the manifest: rikka.shizuku.ShizukuProvider, authority ${applicationId}.shizuku (see its KDoc).
Shizuku.addBinderReceivedListener({
    if (ShizukuPermission.check() == Grant.Allowed) {
        val packages = IPackageManager.Stub.asInterface(ShizukuBinderWrapper(SystemServices.get("package")!!))
        // packages' calls are made by the server, as shell
    } else {
        ShizukuPermission.request(REQUEST_CODE)
    }
}, Delivery.IncludeCurrent)

UserServices.bind(
    UserServiceOptions(UserServiceId(ComponentName(context, MyService::class.java), tag = null), "service"),
    connection,
)
```

## kish

kirizuku's terminal screen exports `kish`, a one-line script that runs kish out of the installed kirizuku APK:

```sh
CLASSPATH=$(pm path moe.shizuku.privileged.api | cut -d: -f2) exec /system/bin/app_process / kish "$@"
```

It passes its arguments to `/system/bin/sh` on the server: `kish -c 'ls /data'`. On a terminal it is interactive, with
the window size followed; its exit code is the shell's (128 plus the signal when one killed it).

The shell's environment and working directory:

- The client's environment is adapted, since a terminal app's paths are private to it: the system's `PATH` goes first,
  `LD_PRELOAD` goes, and an unreachable `HOME` or `TMPDIR` becomes `/data/local/tmp`.
- `KISH_PRESERVE_ENV=1` keeps the client's environment as it is, and `0` uses the server's. Upstream's
  `RISH_PRESERVE_ENV` is read the same way.
- A working directory the server cannot enter becomes `/data/local/tmp`, with a notice.

## Building

`flake.nix` pins the toolchain: JDK 21, Gradle 9, Android SDK 37 with build-tools 36, NDK 29, CMake 3.22, the Rust
nightly that `rust-toolchain.toml` names (through rust-overlay), Corrosion, and the linters below.

The Rust crates are one Cargo workspace (`Cargo.toml`), each crate in its slice's `src/main/rust`. They are `no_std`
with no heap, built with `-Z build-std=core` (`.cargo/config.toml`), and AGP's CMake build drives cargo through
Corrosion for every ABI.

```bash
nix develop
gradle assembleRelease
scripts/check.sh    # every check, in the dev shell; run it before pushing
cargo host-test    # the Rust host tests alone
adb shell settings put global hidden_api_policy 1    # once per device: the server's tests call hidden APIs, as it does
gradle connectedAndroidTest    # the tests that need a device (Parcel, class loading); set ANDROID_SERIAL
```

`scripts/check.sh` runs:

- the formatters in check mode: ktfmt, rustfmt, shfmt, nixfmt;
- shellcheck;
- clippy at its strict groups for every ABI and the host tests, the Rust host tests, cargo deny and cargo machete;
- detekt with every rule, Android lint with every check as an error, and the unit tests;
- a check that `libkish.so` links nothing beyond Android's libc, libm, libdl and liblog;
- the unused-dependency check;
- osv-scanner for advisories and licences.

Kotlin warnings are errors and explicit API mode is on. Every dependency is pinned by its checksum in
`gradle/verification-metadata.xml`; after changing one, refresh it with
`gradle --write-verification-metadata sha256 assembleRelease check connectedAndroidTest`.

## Licence

GPL-3.0 ([LICENSE](LICENSE)). It derives from Shizuku-API, Copyright (c) 2021 RikkaW, under the MIT License
([LICENSES/MIT.txt](LICENSES/MIT.txt)); see [NOTICE](NOTICE).
