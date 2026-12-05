# kirizuku-api

The API of [kirizuku](https://github.com/kasimeka/kirizuku), a Shizuku manager: the library apps use to call Android's
system services with shell (adb) or root identity, the server half that kirizuku embeds, and kish, a shell with that
identity for any terminal app.

It is a Kotlin rewrite of [Shizuku-API](https://github.com/RikkaApps/Shizuku-API). On the wire it is Shizuku: apps built
against any upstream Shizuku-API from 11 on work with kirizuku's server, and this library works with upstream Shizuku
servers from API 13 on. The source API is its own. Sui, the root-only Magisk backend, is not supported.

## Slices

Each is a Gradle module; kirizuku depends on them as `kirizuku.api:<slice>`.

- `protocol`: the wire contract. The AIDL interfaces, the transaction codes, and a typed value for every Bundle the
  two sides exchange (`AttachRequest`, `BindReply`, `PermissionDecision`, `UserServiceOptions`, ...), each parsed once
  at the edge. `moe.shizuku.api.BinderContainer` keeps its upstream name, which is part of the protocol.
- `client`: the app's side. `Shizuku` (the connection), `ShizukuPermission`, `UserServices`, `ShizukuBinderWrapper`,
  `SystemServices`, and `ShizukuManager` for the calls only the manager may make.
- `provider`: `ShizukuProvider`, the content provider the server hands its binder to.
- `server`: `ShizukuServer`, the Shizuku service for clients of every API from 11 on. What is particular to one server
  (its manager, where it keeps permissions, how it starts user services) is a `ServerHost` and a `UserServiceHost`
  that the embedding server implements.
- `kish`: the remote shell, both halves. It speaks upstream rish's transactions, so old rish clients still work.

## Using the client

```kotlin
// In the manifest: rikka.shizuku.ShizukuProvider, authority ${applicationId}.shizuku (see its KDoc).
Shizuku.addBinderReceivedListener({
    if (ShizukuPermission.check() == Grant.Allowed) {
        val packages = IPackageManager.Stub.asInterface(ShizukuBinderWrapper(SystemServices.get("package")!!))
        // packages' calls are made by the server, as shell or root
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

- Under root, the client's environment is kept.
- Under adb it is adapted, since a terminal app's paths are private to it: the system's `PATH` goes first,
  `LD_PRELOAD` goes, and an unreachable `HOME` or `TMPDIR` becomes `/data/local/tmp`.
- `KISH_PRESERVE_ENV=1` keeps the client's environment as it is, and `0` uses the server's. Upstream's
  `RISH_PRESERVE_ENV` is read the same way.
- A working directory the server cannot enter becomes `/data/local/tmp`, with a notice.

## Building

The toolchain comes from the Nix dev shell (the same `flake.lock` as
[gta2-re-android](https://github.com/kasimeka/gta2-re-android)): JDK 21, Gradle 9, Android SDK 37, NDK 29, and the
linters below.

```bash
nix develop
gradle assembleRelease
scripts/check.sh    # every check, in the dev shell; run it before pushing
gradle connectedAndroidTest    # the tests that need a device (Parcel, class loading); set ANDROID_SERIAL
```

`scripts/check.sh` runs:

- the formatters in check mode: ktfmt, clang-format, shfmt, nixfmt;
- detekt with every rule, Android lint with every check as an error, and the unit tests;
- clang-tidy and cppcheck over kish's native code;
- shellcheck;
- the unused-dependency check;
- osv-scanner for advisories and licences.

Kotlin warnings are errors and explicit API mode is on. Every dependency is pinned by its checksum in
`gradle/verification-metadata.xml`; after changing one, refresh it with
`gradle --write-verification-metadata sha256 assembleRelease check connectedAndroidTest`.

## Licence

GPL-3.0 ([LICENSE](LICENSE)). It derives from Shizuku-API, Copyright (c) 2021 RikkaW, under the MIT License
([LICENSES/MIT.txt](LICENSES/MIT.txt)); see [NOTICE](NOTICE).
