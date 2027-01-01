# Rock Updater

Android app (12 or newer) for the **Kospet Rock** (Hopofit C16): updates the watch over Bluetooth, and switches it between
[PebbleOS](https://github.com/TheCez/pebbleos-kospet-rock) and [Espruino](https://github.com/TheCez/espruino-kospet-rock). Both keep their apps
and settings. Get it from [rock-releases](https://github.com/TheCez/rock-releases/releases).

> Unofficial. Not made, endorsed or supported by Kospet, Core Devices, Espruino (Pur3 Ltd), Nordic Semiconductor or DaFlasher.
> Pebble and PebbleOS are trademarks of Core Devices LLC. Names only say what this app works with.
> Flashing a watch can make it unusable: at your own risk.

## What it does

- **Finds updates** for both systems and for itself in [rock-releases](https://github.com/TheCez/rock-releases), once a day and with *Look for new
  versions*. Only a higher build number counts as new. A **Beta** passed the automatic checks but hasn't been tried on a watch yet.
- **Or takes a file**: *Choose file*, for a `…_update.zip` you have.
- **Switches quickly**: each system keeps a packed copy of itself on the watch. A 4 KB program swaps them, without a long transfer.
- **Checks everything**: SHA-256 of each download and part, no packages that touch the bootloader, and the assets by checksum on the watch.

No account, no tracking: it only talks to GitHub and to your watch.

## The first time

The watch needs Espruino's bootloader once, in place of its original firmware. That step is the work of others:

1. [DaFlasher](https://github.com/atc1441/DaFlasherFiles) by atc1441 puts a first Espruino on the watch
2. [fanoush's guide](https://github.com/fanoush/ds-d6/tree/master/espruino/DFU/Magic3) installs the bootloader; the watch then shows up as `DfuTarg`

DaFlasher is only needed this once; a watch that already shows up as `DfuTarg` doesn't need it. Then, with this app: install **Espruino first**, let it start, and switch to PebbleOS from there. All steps:
[how to install](https://github.com/TheCez/rock-releases#install).

## How an update works

1. Checks the file: firmware and (PebbleOS) assets both there, SHA-256, application packages only.
2. Asks the watch which assets it has, and restarts it into update mode (`DfuTarg`). By hand: hold POWER for 6 seconds.
3. Sends the asset installer if the assets differ; the watch stores and compares them.
4. Firmware, in the quickest way that works: the switch program if the watch has a copy of this version; the packed firmware, which stores its copy
   first; or the plain firmware, put in place by the bootloader.
5. Waits for the system to run, and checks the assets again.

Any interruption leaves the watch in update mode: start the update again.

## Inside

- `app/src/main/java/org/rockupdater`: `Online.kt` releases and self-update, `Update.kt` the steps, `Watch.kt` Bluetooth, `Bundle.kt` the update file,
  `UpdateService.kt` background work, `Ui.kt` screens
- `switcher/`: the switch program, and the scripts that make update files. `test.c` cuts the power at many points, `emulate.py` runs the real
  programs on an emulated chip. The stored copies are at `0x2C0000` (PebbleOS) and `0x370000` (Espruino) of the external flash.

`./build.sh [update.zip]` tests and builds `dist/RockUpdater.apk` with JDK 17 and the Android SDK; the tests draw every screen into
`app/build/screens`. Without the release key (`ROCK_APP_KEY`, `ROCK_APP_KEY_PASSWORD`) it signs with your debug key.

**A new version:** raise `versionCode` and `versionName` in `app/build.gradle.kts`, describe it in `CHANGELOG.md`, push to the branch `beta`.
It appears as a beta; **Actions → Release** merges it into `main` and makes it the latest. Secrets: `ROCK_APP_KEY` (base64 of the key store), `ROCK_APP_KEY_PASSWORD`, `RELEASES_KEY`.

## Credits

**atc1441 and [DaFlasher](https://github.com/atc1441/DaFlasherFiles)**, who opened these watches in the first place: without that
work nothing here could be installed. No DaFlasher code or file is used or included.
**[fanoush](https://github.com/fanoush/ds-d6)** for the Rock's bootloader and its guide, **Gordon Williams** for [Espruino](https://www.espruino.com),
**[jeffmer](https://github.com/jeffmer/WatchApps)** for the Rock's first Espruino apps, **Core Devices** for PebbleOS, **Nordic Semiconductor** for the
DFU library (BSD-3-Clause).

## Licence

Apache License 2.0, see `LICENSE`. What the app contains, with its notices: `app/src/main/assets/licences.txt`, also in the app. The switch
programs are signed with Espruino's development key, which Espruino publishes on purpose: the watch's bootloader only takes packages signed with it.
