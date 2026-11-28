# HiView Block

An LSPosed module that keeps Honor's HiView components from running, and from being
updated or reinstalled.

HiView (`com.hihonor.hiview`, `com.hihonor.hiviewpush`, `com.hihonor.hiviewtunnel`) is the
diagnostics / log-collection suite that ships with MagicOS. This module makes sure the
processes are never forked in the first place, and rejects any attempt by the system
updater, App Market or package installer to update or reinstall them.

## Features

- **Never runs** — AMS refuses to start the process at `ProcessList.startProcessLocked`,
  so the app is not even forked. There is no kill-and-restart loop and no periodic wakeup.
- **Never updated / reinstalled** — `PackageManager.getPackageArchiveInfo` and
  `PackageInstaller.createSession` are intercepted inside the installers, so an update or a
  "restore preinstalled app" flow fails with an invalid-APK / blocked-install error.
- **Fallback** — if the AMS-level hooks ever miss (class or method signature changes), the
  process is killed the moment the module is injected, before any app code runs.
- **Fully reversible** — hooks only. No package state is changed, no system partition is
  touched; disabling the module and rebooting restores the original behavior.

## Requirements

- LSPosed 2.2.x (libxposed API 102), Zygisk enabled
- Android 10+ (tested on Android 17 / MagicOS 11, HONOR BRT-AN00)
- The module must be scoped to:
  - `com.hihonor.hiview`
  - `com.hihonor.hiviewpush`
  - `com.hihonor.hiviewtunnel`
  - `com.hihonor.systemappsupdater`
  - `com.hihonor.appmarket`
  - `com.android.packageinstaller`
  - **System Framework** (`system`) — required for the zero-fork behavior

## Installation

1. Sign `HiViewBlock-unsigned.apk` with any keystore (LSPosed does not verify module
   signatures), or use the debug-signed APK from the release page.
2. Install the APK.
3. Open LSPosed, enable **HiView Block** and check the scopes listed above
   (including **System Framework**).
4. Reboot.

After the reboot the HiView processes should be gone from `ps`, and the module log should
show `AMS process-start hooks installed: 4 (system_server)` followed by a handful of
`Blocked process start (...)` lines and no `Blocked at process load` lines.

## How it works

| Layer | Target | Hook | Result |
|---|---|---|---|
| AMS entry | `ProcessList.startProcessLocked(String, ApplicationInfo, ...)` | returns `null` | framework "failed to start" path |
| AMS restart | `ProcessList.startProcessLocked(ProcessRecord, ...)` | `false` / no-op | restart of dead services, on-hold and catch-up starts are refused |
| Process | `ActivityThread` / injection time | `Process.killProcess` | fallback only: no app code runs |
| Installer | `PackageManager.getPackageArchiveInfo` | returns `null` | installer sees an invalid APK and aborts |
| Installer | `PackageInstaller.createSession` | abandon + `SecurityException` | install session is rejected |

Returning `null` at the AMS entry is the same branch the framework itself uses when a
process start is denied (for example when the PCC uid is not allowed or the process is
marked bad), and every caller in the tested ROM handles it as a failed start.

## Notes and limitations

- This module hooks `system_server`. It is verified on the ROM version listed above; on a
  different ROM a method may be missing, in which case the hook is simply not installed and
  the in-process fallback still blocks execution. Keep a way to boot without modules.
- Blocking an exported service makes clients of that service receive an error. A client that
  does not handle it may crash once (for example Honor's `com.hihonor.detectrepair`).
- A full OTA update or a system-side reinstall that bypasses the package installer is outside
  the scope of this module.

## Build

No Gradle. You need JDK 8+, Android build-tools and an `android.jar`:

```sh
ANDROID_JAR=/path/to/android.jar \
D8_JAR=/path/to/build-tools/36.0.0/lib/d8.jar \
XPOSED_API_JAR=/path/to/libxposed-api.jar \
./build.sh                 # unsigned APK
```

Add `KEYSTORE=/path/to/key.keystore ./build.sh --sign` to also produce a signed APK.

## Distribution notice

This project is declared for **dissemination and use on Chinese domestic platforms**.
Mirroring the released APK on those platforms is permitted; please keep the original
repository link and do not modify the module. For other platforms, please link to this
repository instead of redistributing the binary.

## License

MIT
