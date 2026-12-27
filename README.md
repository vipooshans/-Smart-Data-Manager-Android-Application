# Smart Data Manager

An Android app that watches three internet connections, counts the data each one uses, and asks
Android to use the best one your rules allow.

| Priority | Connection | Minimum speed | Default limits |
|---|---|---|---|
| 1 | C-DATA FD614GS1-R58 (fiber) | 10 Mbps | 2,000 MB daytime, shared by both bands |
| 2 | Tozed ZLT P11H (Dialog LTE) | 5 Mbps | 2,000 MB daytime |
| 3 | Phone SIM | none | 1,000 MB daytime, 2,000 MB a day |

Night is 12 AM to 8 AM and day is 8 AM to 12 AM, in Asia/Colombo time. Every value can be changed in the app.

## What Android does and does not allow

**Switching between routers is a request, not a command.** The app uses `WifiNetworkSuggestion`, the
supported API. It offers the wanted router and withdraws the others; Android decides and may take a
minute. You approve this once. If Android does not follow within about 3 minutes, the app says so and links
to the system internet panel. It never reports a switch that did not happen.

**Saved networks win.** If a router is saved in Android's Wi-Fi settings, Android can stay on it
whatever the app asks. Forget both routers there and enter them in the app instead.

**No app can turn mobile data on.** Keep it switched on. When no router is offered, Android falls back to the SIM.

**A router can be tested only while the phone is connected to it.** Until then its internet status is "unknown".

**Sleep delays things.** In Doze, Android postpones network checks and may run the 8 AM and 12 AM changes
late. Removing battery restrictions helps.

**The phone's own connection is what gets switched.** Other devices in the house are not affected.

## How data is counted

The app shows the source beside every figure.

| Source | Covers | Needs |
|---|---|---|
| Whole router, read over SNMP | Every device on the router | A router that answers SNMP on its LAN side |
| This phone, measured by Android | SIM data, exact | Usage access permission |
| This phone only, estimated | Traffic sampled while monitoring runs | Nothing |

Without SNMP, a 2,000 MB router limit is compared with **this phone's** traffic only. Other phones, TVs
and laptops on that router are not seen.

### Router support

No public administration API was found for either exact model, so none is assumed.

- **SNMP:** the app can read the standard IF-MIB counters (`ifHCInOctets`, `ifHCOutOctets`). C-DATA documents
  mention SNMP for related models, mainly for management by the provider. Nothing was found for the ZLT P11H. Use
  *Connections → Edit → Find interfaces* to test your routers.
- **TR-069:** the router reports to the provider's server. A phone on the LAN cannot query it.
- **Web admin pages:** not scraped, because the pages are undocumented and change with firmware.

This has not been tested against either physical router.

## Rules

1. The first matching schedule sets the connection order and whether daytime limits apply.
2. A connection is skipped if it is off, out of allowance, out of range, without internet, or waiting after a failure.
3. The first remaining connection that meets its minimum speed is used.
4. If both routers are slow, the faster one is kept. SIM data is saved for outages unless you choose otherwise.
5. Returning to a better connection waits for the recovery delay (10 minutes). Repeated failures double the wait, up to 2 hours.
6. If every connection is exhausted, the app alerts you. It cannot cut the phone off, so the current connection may stay in use.

## App's own data use

An internet check is one empty HTTPS response, estimated at 5 KB, every 30 minutes. Speed tests are separate:
by default every 2 hours, about 2.5 MB each, never on the SIM. You can change or disable them.

There are no ads, accounts or analytics. The app contacts `connectivitycheck.gstatic.com`,
`speed.cloudflare.com` and, if you enable SNMP, your router. Passwords are encrypted with an Android Keystore key.

## Build and install

You need JDK 17 and Android SDK 36. Android Studio must support Android Gradle Plugin 9.2. The phone needs Android 10 or newer.

```bash
./gradlew :core:test            # rule engine tests, no phone needed
./gradlew :app:assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:connectedDebugAndroidTest   # storage tests, needs a phone or emulator
```

If Gradle cannot find the SDK, create `local.properties` with `sdk.dir=<path to your SDK>`. Without a cable, copy the APK
to the phone and open it; Android asks you to allow installs from that app. A Play Store or release build needs your own signing key.

## First run

1. Tap **Start monitoring**.
2. Allow precise location (Android hides Wi-Fi names without it), notifications and usage access.
3. Open **Networks**, edit each router, and enter its Wi-Fi name and password.
4. Forget both routers in Android's Wi-Fi settings, then accept Android's prompt to let the app suggest networks.
5. Keep mobile data on.
6. Under *Settings → Permissions*, allow location **all the time**. Otherwise, after a phone restart, Android hides Wi-Fi
   names and switching stays paused on Wi-Fi until you open the app. Entering each router's address also avoids this.

*Settings → Demo mode* shows sample numbers under a banner. They are never stored.

## Code layout

| Path | Contents |
|---|---|
| `core/` | Pure Kotlin: rule engine, schedules, usage maths, SNMP codec, unit tests |
| `app/.../data` | Room, DataStore, encryption |
| `app/.../monitor` | Network callbacks, probes, switching, usage tracking, service, worker |
| `app/.../ui` | Compose screens and view models |
