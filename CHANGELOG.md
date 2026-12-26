# Changelog

All notable changes to **Timed Auto-Lock** (`gen5w.autolock`) are documented in this file.

## [v1.7.2] — 2026-12-11

### Changed (Safety)
- **Deprecated & Disabled Timer Fallback (Phone Connection Now Always Required):**
  - Permanently disabled timer-only / fallback locking across both `MainActivity` and `daemon.sh` regardless of any previously saved `use_timer` or legacy `require_phone` setting.
  - Greyed out and disabled the **Timer Fallback** checkbox in the settings UI with an inline explanation: *"This option has been deprecated. Phone connection is now required for Auto-Lock."*
  - If no enabled phone (Wi-Fi or Bluetooth) is detected, auto-locking will never occur (`SKIP_LOCK`). Users upgrading from a previous timer-only configuration are automatically migrated back to `Wi-Fi` + `Bluetooth` triggers, and the UI guardrail ensures at least one phone trigger remains selected.

### Added
- **GitHub-Only Timer Edition (`gen5w.autolock-1.7.2-timer-USB.zip`):** Added an opt-in Timer Edition built alongside every release on GitHub only (not published on the NEMESIS App Store; manual USB updates required). It includes all `v1.7.2` fixes and features while re-enabling the `Timer Fallback` trigger (`Wi-Fi > Bluetooth > Timer Fallback`) for users who rely on wired CarPlay or non-paired drivers and accept the higher lockout risk.
- **Read-Only BCM Diagnostic Tool (`tools/diagnostics/gen5w-bcm-diag-USB.zip`):** Added a safe, read-only USB diagnostic script to capture `/data/nemesis/autolock` state, live `IBCMService`/`IBCMListener` AIDL signatures, and read-only BCM getter output for troubleshooting unsupported vehicle firmwares.

---

## [v1.7.1] — 2026-12-10

### Fixed (Critical — Head-Unit `system_server` Reboot Fix)
- **Eliminated `system_server` Crash (`bad array lengths`) on Digital Key / Modem Info Callbacks (Ioniq 6 & Gen5W):**
  - Replaced our handwritten raw `Binder` (`onTransact`) listener in `AutoLockBridgeService` with a real concrete subclass of the vehicle's own `com.hkmc.bcm.IBCMListener$Stub` generated dynamically at runtime (`BcmStubDexGenerator.java` + `DexClassLoader`, cached per `ro.build.fingerprint`).
  - Previously, `IBCMListener` callbacks with `inout`/`out` `byte[]` parameters (`onDigitalKeyDataChanged`, `onModemInfoChanged`) expected the listener's reply Parcel to write back the array; our raw `Binder` returned only `reply.writeNoException()`, causing `Parcel.readByteArray()` inside `system_server`'s `BCMService` to throw `RuntimeException: bad array lengths` and reboot the head unit.
  - Now Hyundai/Mobis's own compiled `IBCMListener$Stub.onTransact()` handles 100% of Parcel reading and `inout`/`out` array write-backs for every callback on every firmware, while `registerBCMListener` / `unregisterBCMListener` call through `IBCMService$Stub$Proxy` directly (zero manual `Parcel` or `transact()` calls remain). Fails closed if Stub generation ever fails.

---

## [v1.7.0] — 2026-12-09

### Security & Safety
- **Dynamic BCM AIDL Resolution & Fail-Closed Safety (Fixes Issue #5):** Removed all hardcoded `com.hkmc.micom.bcm` Binder transaction numbers (`1`, `2`, `5`, `17`, and callback code `2`) from both `AutoLockBridgeService.java` and `daemon.sh`.
  - At startup, `AutoLockBridgeService` verifies `INTERFACE_TRANSACTION` (`getInterfaceDescriptor() == "com.hkmc.bcm.IBCMService"`) against the live head unit and dynamically reflects `IBCMService$Stub` and `IBCMListener$Stub` from the car's own framework to validate exact method parameter signatures and resolve `TRANSACTION_*` codes for `registerBCMListener`, `unregisterBCMListener`, `lockDoor(boolean)`, `getIGNStatus()`, `onDoorAllStateChanged(10 ints)`, and `onIgnitionChanged(int)`.
  - Writes verified codes to `/data/nemesis/autolock/bcm_tx` scoped to the current kernel `boot_id` and `ro.build.fingerprint`; if any check fails or the file is stale after a firmware update, both the bridge service and `daemon.sh` **fail closed** (no BCM calls are sent) and `MainActivity` displays an incompatible-firmware safety banner.
- **App-Side Ignition Tracking & Strict Parcel Parsing:** Moved ignition state monitoring into `AutoLockBridgeService` (`onIgnitionChanged` callback + typed `getIGNStatus()` proxy -> `/data/nemesis/autolock/ign_state`, boot-scoped), eliminating the 1-second root `service call` polling loop in `daemon.sh`. Tightened the daemon fallback parser to require exact `Result: Parcel(00000000 00000001` / `00000000 00000000` headers instead of loose `*00000000*` matching.

### Fixed
- **Post-Lock Physical Confirmation:** After invoking the resolved `lockDoor(true)` transaction, `daemon.sh` now checks BCM `lock_state` for up to 3 seconds and logs `CONFIRMED` (`state=locked`) only when all four cabin doors actually report locked, or logs `WARN` (`state=lock_unconfirmed`) if the API call returned without physically locking the doors (allowing clear diagnosis on vehicles whose BCM/IBU does not honor AVN lock commands).
- **KitKat UI Crash on Exit / Back (`SecurityException: getTasks()`):** Declared `android.permission.GET_TASKS` in `AndroidManifest.xml` (normal permission on API 19) and added a `safeExit()` / `onBackPressed()` fallback in `MainActivity.java` to prevent crashes in Mobis's modified `ActivityManagerService.finishActivity()` on firmwares such as `DL3.KOR.0000.V039.001.260902`.

---

## [v1.6.7] — 2026-12-01

### Fixed
- **Gen5W / Broadcom Bluetooth Detection Without A2DP:** Diagnostic capture on Gen5W (`Android 4.4.2`, `com.broadcom.bt`) showed that `getProfileConnectionState(0..25)` returns `0` for all profiles when Media Audio (A2DP) is disabled and that `BluetoothDevice.isConnected()` does not exist on this OEM framework (`NoSuchMethodException`). Updated `AutoLockBridgeService.isBluetoothPhoneConnected()` to use Gen5W's actual Broadcom/Android Bluetooth APIs:
  1. `BluetoothAdapter.getConnectedHfpAddr()` to detect active HFP hands-free phone connections directly.
  2. Existing per-profile checks (`HEADSET`, `A2DP`, `PBAP`, `MAP`, `A2DP_SINK`, `HEADSET_CLIENT`, `PBAP_CLIENT`, `MAP_CLIENT`).
  3. Per-device bonded phone ACL check via `BluetoothDevice.getAclState()` (Gen5W/Broadcom) in addition to `BluetoothDevice.isConnected()` (AOSP), filtered by `isPhoneDevice(...)`.
  4. `BluetoothAdapter.getConnectionState() == STATE_CONNECTED` fallback when only phones are bonded (or per-device ACL reflection is unavailable), preventing false positives from non-phone Bluetooth accessories.
- **`tail`-Free Log Trimming in `daemon.sh`:** Added a pure-shell fallback to trim `/data/nemesis/autolock/autolock.log` to 200 lines on `IGN ON` on Gen5W firmwares where `tail` is not installed, preventing stale `0`-byte `autolock.log.tmp` files.

---

## [v1.6.6] — 2026-11-30

### Fixed
- **Bluetooth Detection Without Media Audio (A2DP) on Android 4.4:** Guarded every `BluetoothAdapter.getProfileConnectionState(profile)` call individually in `AutoLockBridgeService` so unsupported Android 4.4 profile IDs (`11`/`16`) throwing `IllegalArgumentException` no longer abort the check before reaching bonded phone ACL detection (`BluetoothDevice.isConnected()`). Phones paired with only HFP (Phone Calls), PBAP (Contacts), and/or MAP (Messages) — such as when Media Audio is disabled for an in-car AA/CarPlay box like MStick4 — are now detected properly.
- **UUID-Based Phone Matching:** Expanded bonded phone matching (`isPhoneDevice`) to check standard phone profile UUIDs (`HFP AG`, `HSP AG`, `A2DP Source`, `PBAP`, `MAP`) in addition to `BluetoothClass.Device.Major.PHONE`, while continuing to ignore non-phone Bluetooth accessories like OBD2 dongles.

---

## [v1.6.5] — 2026-11-29

### Added
- **Selectable Lock Triggers (`Wi-Fi`, `Bluetooth`, `Timer Fallback`):** Replaced the single `Require Phone` checkbox with three independent trigger toggles following a **`Wi-Fi > Bluetooth > Timer Fallback`** priority waterfall (defaults: `Wi-Fi` **ON**, `Bluetooth` **ON**, `Timer Fallback` **OFF**).
  - Unchecking **Wi-Fi** completely skips Wi-Fi ARP/ping checks and ignores always-in-car CarPlay/Android Auto devices or home driveway Wi-Fi, allowing Bluetooth-only operation.
  - Unchecking both **Wi-Fi** and **Bluetooth** with **Timer Fallback** checked runs in pure timer-only mode.
  - Includes a UI guardrail preventing unchecking the last remaining trigger and seamless upgrade migration from `v1.6.x`'s `require_phone` setting.
- **Trigger-Aware Live Status & Workflow UI:** The status box and top dynamic workflow now reflect only enabled triggers (`Active Triggers: ...`, cyan `Timer Only Mode (Phone Ignored)`, amber `No Phone Detected — Timer Fallback`, or red `Required to Lock`).

---

## [v1.6.1] — 2026-11-29

### Fixed
- **Eliminated `ps` `SIGPIPE` Tombstone Crashes (PR #4 by `@JMK-labs`):** Removed `-q` from `ps | grep` in `daemon.sh` so `grep` drains `ps` to EOF instead of closing the pipe early and causing Android 4.4 `debuggerd` to write a `/data/tombstones` crash file every ~15 seconds.
- **Removed Remaining Early-Exit Pipes in Daemon Loop:** Replaced `echo "$ign_raw" | grep -q` and `echo "$pout" | extract_ping_ms` with pure-shell `case` and argument passing in `daemon.sh` to avoid unnecessary per-second subprocess forks and pipe exits.

---

## [v1.6.0] — 2026-11-20

### Added
- **Require Phone Setting (Default ON):** Added the **Require Phone (Wi-Fi or Bluetooth)** checkbox on the settings screen (enabled by default). When checked, auto-locking requires a detected phone to disconnect/drop signal and will not fall back to locking purely on the timer alone unless manually unchecked.
- **Skip Redundant Lock Commands:** Checks door unlock states (`onDoorAllStateChanged` -> `/data/nemesis/autolock/lock_state`) right before locking and skips issuing `lockDoor(true)` if all four cabin doors are already locked (e.g., via exterior handle or key fob).
- **Post-Lock Door Re-Open Re-Arming:** Opening a monitored door while the head unit is still awake after a completed lock/skip cycle now automatically re-arms a fresh countdown + phone-drop cycle (grabbing an item from the car won't leave it unlocked afterward).
- **Expanded Automotive Bluetooth Detection:** Added head-unit sink/client profile checks (`A2DP_SINK`, `HEADSET_CLIENT`) alongside `HEADSET`/`A2DP` and bonded `BluetoothClass.Device.Major.PHONE` connection checks (ignoring non-phone accessories like Bluetooth OBD2 dongles).

### Fixed & Improved
- **Multi-Peer Wi-Fi ARP Scanning:** `daemon.sh` now prioritizes `p2p*` interfaces and iterates across multiple `/proc/net/arp` entries (testing the last active peer first) so stale router or prior-device ARP entries cannot hide an active Wireless CarPlay / Android Auto phone.
- **BCM Service Reconnect & Watchdog:** Added `IBinder.isBinderAlive()` and `linkToDeath` auto-reconnection in `AutoLockBridgeService` plus a ~15s `ps` watchdog in `daemon.sh` to recover cleanly across warm head-unit sleep or early boot.
- **Atomic IPC File Updates & Race Hardening:** Switched Java and daemon state/config writes to atomic `.tmp` + `rename` with `0666` permissions, added sub-second door open/close sequence counters (`cabinEventSeq` / `allDoorEventSeq`), preserved `IGN` state across transient Binder errors, added 5s Wi-Fi disconnect hysteresis while driving, and paused the 8-second safety disclaimer countdown if the app is backgrounded.

---

## [v1.5.0] — 2026-11-15

### Added
- **Automatic Wi-Fi Direct Proximity Detection:** Automatically detects phones connected via Wireless CarPlay / Android Auto (`wlan0` peer reachability) and holds off auto-locking after the timer expires until the phone drops out of range (~15–20 ft outside the vehicle).
- **Automatic Phone Priority & Fallback:** Automatically selects **Wi-Fi Direct** first, falls back to **Bluetooth (`HFP` / `A2DP`)** if no Wi-Fi Direct phone is detected, or runs on the **timer alone** if no phone is connected (no manual Bluetooth toggle required).
- **Live Phone Status Box:** Added a status indicator box with a green/red light displaying `Wi-Fi Direct Phone Connected`, `Bluetooth Phone Connected`, or `No Phone Detected, Timer only`.
- **Master Auto-Lock Switch (Default OFF):** Added a prominent **Master Auto-Lock** switch on the settings page (defaulting to **OFF** on fresh install so users must open the app and acknowledge the safety warning before enabling); switching it **OFF** immediately updates the top workflow display to show that auto-locking is disabled.
- **Dynamic Workflow Panels:** Top workflow diagram now updates live based on the Master switch, selected delay, hatchback option, and detected phone connection.
- **Ignore Hatchback Setting:** Added the **Ignore Hatchback being open** checkbox (default **ON**); when unchecked, the timer and final lock check wait for the rear hatch to close as well.
- **Large Touch Delay Stepper:** Replaced the slider with a high-visibility number box and large `-` / `+` touch buttons (`5s`–`20s`) with instant `✓ Saved` confirmation.
- **Opt-In USB Troubleshooting Log:** Writes logs to `autolock.log` on the root of a USB drive only if an existing `autolock.log` file is already present on the drive; keeps internal `/data/nemesis/autolock/autolock.log` bounded.

### Changed
- Redesigned the main UI layout for `1280x720` automotive readability and extended the launch key-fob safety warning countdown from 5 seconds to 8 seconds.

---

## [v1.0.0] — 2026-11-13

### Added
- Initial release of **Timed Auto-Lock** (`gen5w.autolock`) for NEMESIS-equipped Hyundai/Kia Gen5W head units (tested on '22 Hyundai Ioniq 5 Limited).
- 5-second countdown safety acknowledgement screen warning that key fob presence inside the vehicle is not checked.
- Background `AutoLockBridgeService` + `BootReceiver` and root `autolock-daemon` (`daemon.sh`) monitoring ignition (`IGN OFF`), 4 cabin doors (excluding rear hatch), configurable `5s`–`20s` delay, and optional Bluetooth disconnect check.
- Custom padlock + clock launcher icon (`ic_launcher.png`).
