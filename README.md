# FTV IR Manager

A tiny, zero-Gradle Android TV app for programming the IR blaster (Power, Volume Up/Down, Mute) inside a paired Amazon Fire TV BLE remote (tested on PID `0x0413`, `B8:5F:98:BC:37:A8`) directly from LineageOS / Android TV — no Fire OS required.

## Features

- **Bundled starter profile:** **LG AKB72915207 / DM2780D-PZ** (`NEC` `0x04` / `0x20DF`, 38 kHz), compiled into the remote's native 10-µs keymap format with a SHA-256 checksum.
- **Browse Online IR DB:** fetches TV brands and `.ir` profiles live from [Flipper-IRDB](https://github.com/Lucaslhm/Flipper-IRDB) (no auth or Amazon token needed), parses `raw` and `parsed` (`NEC`, `NECext`, `Samsung32`) codes on-device, compiles the SHA-256-verified keymap binary, and caches it locally in app storage.
- **Recent / Quick Switch History:** every pushed profile is saved with a timestamp so switching between TVs is one click away.
- **Power → Input Macro:** optionally append a discrete `HDMI1`–`HDMI4` or `Input` IR action after `Power` with a configurable boot delay (`3s`/`5s`/`7s`/`10s`), stored per profile.
- **Per-profile Test Blast:** send a single fire-once IR blast for `Power`, `VolumeUp`, `VolumeDown`, `Mute`, `Input`, or `HDMI1`–`HDMI4` before overwriting the active table.
- **Select Remote & Delete Saved Profiles:** pick any bonded BLE remote (persisted in `SharedPreferences`), delete cached online profiles, and clear logs directly from the TV UI.
- **Android TV friendly:** full D-pad navigation with `LEANBACK_LAUNCHER` support (shows up natively in FLauncher).

## How it works (BLE KEYMAP service)

The Fire TV remote exposes a vendor GATT service (`fe151500-5e8d-11e6-8b77-86f30ca893d3`):

| Characteristic | UUID | Purpose |
|---|---|---|
| `MAPPING` | `fe151501-5e8d-11e6-8b77-86f30ca893d3` | Bulk table write (<=200 B chunks); read back `byte[0] == 0x02` on success |
| `CONTROL` | `fe151502-5e8d-11e6-8b77-86f30ca893d3` | Opcodes (`0x01` switch, `0x02` start table, `0x05` commit blast, read inventory) |
| `BLAST` | `fe151503-5e8d-11e6-8b77-86f30ca893d3` | Fire-once single-button IR payload |

**Table install sequence:**
1. `CONTROL` ← `02 01 <uuid16> 0000 <len16_le>`
2. `MAPPING` ← `<compiled table> + SHA-256(table)` in MTU-sized chunks (up to 200 B)
3. `MAPPING` → read; verify `byte[0] == 0x02`
4. `CONTROL` ← `01 <uuid16> 00` (activate table)

Scan IDs for PID `0x0413`: `Power=2`, `VolumeUp=6`, `VolumeDown=9`, `Mute=18`.

## Install & Usage

```sh
adb install -r ftv-ir-manager.apk
adb shell pm grant com.ftvir.pusher android.permission.BLUETOOTH_CONNECT
```

Open **FTV IR Manager** from your launcher, or trigger actions headlessly over ADB:

```sh
# Push a bundled profile
adb shell am start -n com.ftvir.pusher/.MainActivity \
  --es action push --es profile lg-akb72915207

# Fire-once test blast
adb shell am start -n com.ftvir.pusher/.MainActivity \
  --es action blast --es profile lg-akb72915207 --es button Power

# Read table inventory from CONTROL
adb shell am start -n com.ftvir.pusher/.MainActivity \
  --es action inventory
```

## Build locally

Requires JDK 17, `zip`, and Android SDK (`build-tools;36.0.0` and `platforms;android-34`):

```sh
chmod +x build.sh
./build.sh
```

Output APK is written to `build/ftv-ir-manager.apk`. On NixOS:

```sh
nix shell nixpkgs#jdk17 nixpkgs#zip -c ./build.sh
```

## CI & Releases

GitHub Actions (`.github/workflows/build.yml`) builds and signs the APK on every push/PR to `main`, uploads it as an artifact, and automatically publishes a GitHub Release when a `v*` tag is pushed.

## Note on Amazon's IDC DB

Amazon's official cloud IR database (`idc-service-oz*.amazon.com`) requires a valid `x-amz-access-token` from a signed-in Fire TV / Alexa account and returns HTTP 403 otherwise. This app uses Flipper-IRDB for live unauthenticated browsing.
