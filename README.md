# Quest Pro Dock Proximity Fix

An Xposed / Vector module for the Meta Quest Pro (`seacliff`) that re-enables the real proximity sensor and triggers fast sleep while the headset is charging on the dock—fixing Singularity's `prox_close` keeping the display awake on the dock.

> Tested on Meta Quest Pro (`seacliff`) with Singularity temp root / Vector.

## Why this exists

When Singularity's **Disable Proximity Sensor** toggle is enabled, it broadcasts `com.oculus.vrpowermanager.prox_close` to lock `VrPowerManagerService` into `VirtualProxState=CLOSE` (`HEADSET_MOUNTED`).

While great for keeping the headset awake when taking it off your face during normal use, it has an annoying side effect on the Quest Pro charging dock: the headset thinks it is still mounted, keeping the displays on indefinitely while docked. Even after re-enabling the real proximity sensor, a long **Auto-Sleep Headset** timeout (e.g. 5+ minutes) leaves the headset sitting on a grey unmounted screen, and brief dock contact flickers can wake it back up from standby.

## What this module does

The module hooks `VrPowerManagerService` inside `system_server` (`system` scope) via Vector / LSPosed and:
1. **Re-enables the real proximity sensor on dock**: When `onDockstateChanged()` transitions to `DOCKED` while `VirtualProxState=CLOSE`, it dispatches `com.oculus.vrpowermanager.automation_disable` so the headset properly transitions to `HEADSET_UNMOUNTED`.
2. **Blocks `prox_close` while docked**: Intercepts external `com.oculus.vrpowermanager.prox_close` broadcasts while `mDocked == true` and remembers to restore it on undock.
3. **Fast-sleep on dock (`5s`)**: Shortens only the single pending `MSG_AUTOSLEEP_TIMER_EXPIRED` message on `VrPowerManagerService`'s `mMainHandler` to **5 seconds** while docked, without modifying your Quest **Auto-Sleep Headset** setting.
4. **Mount-gated restore on undock**: Does **not** blindly send `prox_close` when undocked—keeps the real proximity sensor active until `onMountStateChanged(true)` confirms you actually put the headset on while undocked. That way, dock power outages, unplugged docks, or brief dock contact flickers never wake the headset from `STANDBY` or drain the battery.

## Safety

- Temp-root safe: does **not** touch `/persist`, `/boot`, `/vendor`, or `/system`.
- Runs strictly in RAM inside `system_server` via Vector / LSPosed.
- Reversible at any time by disabling the module in Vector or uninstalling the APK.

## Installation

1. Build or install the APK:
   ```bash
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
2. Set scope to `system/0` in Vector / LSPosed:
   ```bash
   adb shell su -c "/data/adb/modules/zygisk_vector/cli scope set com.lunarstar.qprodockprox system/0"
   ```
3. Enable the module:
   ```bash
   adb shell su -c "/data/adb/modules/zygisk_vector/cli modules enable com.lunarstar.qprodockprox"
   ```
4. Soft-restart `system_server` (keeps temp root intact):
   ```bash
   adb shell su -c "killall system_server"
   ```

## Verification

Check Vector module logs:
```bash
adb shell su -c "grep -i QProDockProx /data/adb/lspd/log/modules_*.log | tail -n 20"
```
You should see:
```text
[QProDockProx] Target process detected: android (VrPowerManagerService found)
[QProDockProx] Successfully hooked VrPowerManagerService.onDockstateChanged()
[QProDockProx] All QProDockProx hooks installed!
```
When docking the headset:
```text
[QProDockProx] Headset docked while VirtualProxState=CLOSE -> re-enabling real prox sensor (automation_disable)
[QProDockProx] Shortened autosleep timer while docked -> 5000ms
```

Check `VrPowerManagerService` state:
```bash
adb shell dumpsys vrpowermanager | head -n 15
```

## Uninstalling

Disable without removing:
```bash
adb shell su -c "/data/adb/modules/zygisk_vector/cli modules disable com.lunarstar.qprodockprox; killall system_server"
```

Remove completely:
```bash
adb uninstall com.lunarstar.qprodockprox
```
