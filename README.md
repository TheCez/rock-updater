# Rock Updater

> Unofficial. Not made, endorsed or supported by Kospet, Core Devices, Espruino (Pur3 Ltd) or Nordic Semiconductor.
> Pebble and PebbleOS are trademarks of Core Devices LLC. Names only say what this app works with.
> Flashing a watch can make it unusable: at your own risk.

Android app (12+) that updates a Kospet Rock and switches it between PebbleOS and Espruino (C16 Open).
Choose each system's file once (`rock_<name>_update.zip`, `rock_espruino_update.zip`): the app keeps its own copy and sorts it
by what's inside. Then: Update the running system, or Switch to the other one. Both systems' data stay on the watch:
Espruino has the first 2 MB of its flash, PebbleOS the rest.

1. Checks the file: firmware and (PebbleOS) assets both there, SHA-256, application packages only.
2. Asks the watch which assets it has (CRC), and restarts it into DfuTarg. Firmware before 2027-01-01 can't: hold POWER 6 s.
   Espruino is asked over its Bluetooth console (`dfu()`); by hand: Settings, Utilities, Reboot to DFU.
3. Sends the asset installer if the assets differ; the watch stores and compares them, and returns to DfuTarg.
4. Firmware, in the quickest way that works (`Way` in `Update.kt`):
   - the watch has a copy of this version: sends the 4 KB switch program from the app's assets; it unpacks the copy into place
   - otherwise `store.zip`: the packed firmware with the same program, which stores the copy first (replacing the old one)
   - if the watch comes back to DfuTarg from both, or the file is older: `firmware.zip`, straight into place by the bootloader
5. Waits for the system to run; PebbleOS's assets are checked again by CRC.

Any interruption leaves the watch in DfuTarg: start the update again, or use nRF Connect with the `_dfu.zip` files.

- `Update.kt` the steps, `Watch.kt` Bluetooth, `Bundle.kt` the file, `UpdateService.kt` background work, `Ui.kt` screens
- `switcher/` the switch program: `build.sh` makes the two in `app/src/main/assets`; the bundle scripts below call it for `store.zip`.
  `test.c` cuts the power at many points, `emulate.py` runs the real programs on an emulated CPU. Copies: 0x2C0000 and 0x370000 of the
  external flash, unused by both systems.
- Watch side: `nordic_dfu_service.c` in PebbleOS, `asset_installer/` and `scripts/make_update_bundle.py`, `scripts/make_espruino_bundle.py` in `../kospet_rock_pebble_os`
- Transfers: Nordic's Android DFU library (BSD-3-Clause)

Build and test: `./build.sh [update.zip]` -> `dist/RockUpdater.apk`; the tests draw every screen into `app/build/screens`.
Java 17, Gradle's cache and the Android SDK links live in `.tools` (not in git); without it, `./gradlew :app:assembleDebug` with your own
JDK 17 and Android SDK. Rebuilding the switch programs needs the PebbleOS port next to this folder, as `kospet_rock_pebble_os`, and this
folder named `kospet_rock_updater`. The APK is signed with this computer's debug key.

## Licence

Apache License 2.0, see `LICENSE`. What the app contains, with its notices: `app/src/main/assets/licences.txt`, also in the app under
"About and licences". The switch programs are signed with Espruino's development key, which Espruino publishes on purpose
(`targets/nrf5x_dfu`): the watch's bootloader only takes packages signed with it.
