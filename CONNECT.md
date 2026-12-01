# Putting ACMO on the tablet

How to get the face app from this Mac onto the **Redmi Pad 2** — cable first,
then wirelessly once the tablet is mounted in the robot. The build itself is
covered in [`software/README.md`](software/README.md); this file is only about
the tablet.

> Installed and launched on the Redmi (serial `b15f152c`, model `2603ARP14G`,
> Android 16) on 2026-09-17 over USB — mic permission granted, no crash. The
> HyperOS menu labels below were not each re-checked on that device; where one
> differs the symptom and fix are in §8. §6 (HyperOS killing background apps) is
> still untested over a long run.

```
 Mac ──USB-C──▶ tablet          first time: authorise the Mac, install
 Mac ──Wi-Fi──▶ tablet          after that: adb pair / adb connect, no cable
```

## 1. The Mac side

**`adb` does not work by itself on this Mac:**

```
$ adb devices
zsh: command not found: adb
```

It is installed — `~/Library/Android/sdk/platform-tools/adb` — but that folder
is not on `PATH`. Every `adb …` command in this file assumes you have fixed
that, one of two ways:

**Once, for good** (then open a new terminal, or run `exec zsh`):

```sh
echo 'export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"' >> ~/.zshrc
exec zsh
adb version        # Android Debug Bridge version 1.0.41 / 36.0.2
```

**Or just for this terminal window** — paste this first, every time you open
a new one:

```sh
export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"
```

(Or type the full path each time: `~/Library/Android/sdk/platform-tools/adb devices`.)

Gradle needs Studio's JDK:

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
```

The Gemini key is already in `software/local.properties` on this Mac, so there
is no key step — on any other machine, see *Setup* in `software/README.md`
first, or the build produces an APK that fails every request.

## 2. The tablet side — Developer options on HyperOS

Xiaomi hides these in two different places and gates installing over USB behind
a Mi account. Labels below are HyperOS 2 wording; if yours differ, the wording
moves but the order does not. Check what you are actually running once you are
connected:

```sh
adb shell getprop ro.build.version.release       # Android version
adb shell getprop | grep -i 'mi.os\|miui'        # HyperOS / MIUI version
```

1. **Settings → About tablet** → tap **OS version** seven times → *You are now a
   developer*.
2. **Settings → Additional settings → Developer options** (not under *System*
   like stock Android).
3. Turn on, in this order:
   - **USB debugging** — the one that makes `adb devices` see the tablet.
   - **Install via USB** — the one that lets `adb install` write to it.
   - **USB debugging (Security settings)** — optional; only needed if you want
     to drive the tablet's UI from `adb shell input`. It asks for a Mi account
     too, so skip it unless something needs it.

**The Xiaomi gotcha:** *Install via USB* asks you to sign in to a Mi account
before it will stay on (on cellular models it has also historically demanded a
SIM). Without it the tablet connects fine and then installs fail with:

```
adb: failed to install ... INSTALL_FAILED_USER_RESTRICTED: Install canceled by user
```

That message means one of two things, neither a broken APK:

- **Nobody tapped the dialog.** Every adb install makes the tablet show
  *Install via USB? — ACMO — Install / Deny (10)*, and it **cancels itself after
  ten seconds**. Have the tablet in your hand, retry, tap **Install**, and tick
  **Remember my choice** so it stops asking.
- *Install via USB* is off, or wants a Mi account first: sign in on the tablet,
  toggle it off and on, retry. If permission dialogs
(the microphone prompt in §5) misbehave afterwards, the standing HyperOS
workaround is **Developer options → Turn off MIUI optimization**, then reboot.

## 3. Connecting over USB (do this once)

1. Plug the tablet into the Mac with a USB-C **data** cable — charge-only cables
   are a real and silent failure; the tablet charges and `adb devices` shows
   nothing.
2. On the tablet, pull down the notification for the USB connection and set it
   to **File transfer / Android Auto** (*Charging only* hides the ADB endpoint).
3. A dialog appears: **Allow USB debugging?** — tick *Always allow from this
   computer* and accept. If it never appears, run `adb kill-server && adb
   devices` to force it.

```sh
adb devices -l
# List of devices attached
# a1b2c3d4    device product:... model:Redmi_Pad_2 ...
```

`unauthorized` means step 3 was not accepted; `offline` usually means the cable
or `adb kill-server`.

## 4. Installing

**There is an emulator running on this Mac** (`emulator-5554`, a Pixel Tablet).
`./gradlew :app:installDebug` installs to *every* attached device, so always
name the target:

```sh
cd software
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_SERIAL=<the serial from adb devices>     # the Redmi, not emulator-5554
./gradlew :app:assembleDebug :app:testDebugUnitTest      # build + tests
./gradlew :app:installDebug                              # install to $ANDROID_SERIAL
```

Or install the APK the build already produced:

```sh
# from software/
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

`-r` replaces an existing install and keeps its data. The first build downloads
the 40 MB Vosk model, so it takes a while; later ones do not.

The remote console (`software/remote`) talks to the app on port 8765. Forward
it once per adb session and the console's default address just works:

```sh
adb forward tcp:8765 tcp:8765        # localhost:8765 on the Mac -> the app on the tablet
```

From Android Studio: the device appears in the toolbar's device menu — pick the
Redmi, not the emulator, and press Run.

Launch it by hand if you want: `adb shell am start -n com.acmqu.acmo/.MainActivity`,
or tap **ACMO** in the launcher. To make it talk from the shell without saying
the wake word (the prompt goes to the model as if typed in dev mode):

```sh
adb shell am start -n com.acmqu.acmo/.MainActivity --es prompt "'say hello to Hakim'"
```

## 5. First run on the tablet

- **Microphone.** The app asks on first launch; allow it. Deny it and ACMO
  says *"I need the microphone to hear you"* and does nothing else — grant it in
  **Settings → Apps → Manage apps → ACMO → Permissions** and reopen the app.
- **The model unpack.** The first launch spends a few seconds unpacking the
  wake-word model before it starts listening. The face is idle meanwhile.
- **Text-to-speech.** ACMO speaks through Android's TTS engine.
  **Settings → Additional settings → Accessibility → Text-to-speech output** —
  check that an engine is set and that English (and Arabic, if you want Arabic
  replies) are downloaded. Xiaomi builds in some regions ship without Google's
  engine: install *Speech Recognition & Synthesis* (Google Speech Services) from
  the Play Store and select it. No voice, no answers — the face will move and
  say nothing.
- **Internet.** Every exchange goes to Gemini. The tablet must be on Wi-Fi with
  internet; only the wake word works offline.
- Then: say **"hey ACMO"** and talk. Watch it work with
  `adb logcat -s MicPipeline Brain LiveSession AudioOut MainActivity`.

## 6. Keeping it running in the robot

HyperOS is aggressive about background apps, and ACMO holds a microphone thread
open forever — the default settings will kill it.

- **Settings → Apps → Manage apps → ACMO → Battery saver → No restrictions.**
- **Autostart** on, in the same screen, so it comes back after a reboot.
- In **Recents**, pull down on the ACMO card (or long-press it) and **lock** it,
  so "clear all" leaves it alone.
- **Screen pinning** so visitors cannot leave the face: Developer/Security
  settings → *Pin app*, then pin ACMO from Recents. The app already keeps the
  screen on and hides the system bars itself.
- Keep the tablet plugged in. The app never sleeps the screen, so the battery
  will not last a demo.

**One constraint worth knowing now:** the ESP32 serves its own `mascot-robot`
Wi-Fi network with no internet. The tablet cannot be on that network and talk to
Gemini at the same time. When the face starts driving the wheels
(`GET /move?name=…`), one side has to change — the simplest being the ESP32
joining the room's Wi-Fi instead of hosting its own. See
`hardware/wheel-control/README.md`.

## 7. Wireless debugging (once it is mounted)

Android 11+ pairs over Wi-Fi, so you never have to unmount the tablet to
reinstall. Mac and tablet must be on the **same** Wi-Fi network.

1. **Developer options → Wireless debugging** → on.
2. Tap **Pair device with pairing code**. It shows an IP, a **pairing port**,
   and a six-digit code. Keep that screen open — the pairing port dies when you
   close it.
3. On the Mac:

   ```sh
   adb pair 192.168.1.42:37419      # IP:PAIRING port, then paste the code
   adb connect 192.168.1.42:41233   # IP:port from the Wireless debugging screen
   ```

   **The two ports are different.** The pairing port is on the pop-up; the
   connection port is on the main *Wireless debugging* screen underneath the
   device name.
4. `adb devices` now lists `192.168.1.42:41233`. Use that as `ANDROID_SERIAL`
   and install exactly as in §4.

**After a reboot, only the pairing survives.** *Wireless debugging* itself
switches off, and when you turn it back on the connection port is a new random
one — so someone has to touch the tablet: enable *Wireless debugging*, read the
new `IP:port` off that screen, and `adb connect` to it. You do not have to pair
again. Give the tablet a DHCP reservation on the router so at least the IP
stays put.

The same `adb forward tcp:8765 tcp:8765` works over Wi-Fi adb, so the remote
console needs no cable either.

## 8. When something is wrong

| Symptom | Where to look |
| --- | --- |
| `zsh: command not found: adb` | `PATH` (§1) — paste the `export PATH=…` line first |
| `adb devices` empty | Charge-only cable, USB mode not *File transfer*, or USB debugging off (§2, §3) |
| `unauthorized` | The *Allow USB debugging* dialog was not accepted — `adb kill-server`, replug |
| `INSTALL_FAILED_USER_RESTRICTED` | *Install via USB* / Mi account (§2) |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | A different build is installed: `adb uninstall com.acmqu.acmo`, install again |
| Installed to the wrong device | `ANDROID_SERIAL` unset and the emulator took it (§4) |
| Face idles, never wakes | The wake word is not being heard — `adb logcat -s MicPipeline` for `wake heard:` lines, then tune `WakeWord.VARIANTS` (see `software/README.md` § Tuning) |
| It says "I need the microphone" | Permission denied — grant it in Settings → Apps → ACMO and reopen |
| It says "I have no Gemini API key" | The APK was built without a key — see §1, rebuild |
| Wakes, then a sad face and an apology | Network or API error — `adb logcat -s Brain LiveSession` (`conversation failed`, `session lost`); check Wi-Fi |
| Face moves, no sound | No TTS voice or media volume at zero (§5); five taps top-left opens settings |
| App dies when left alone | Battery restrictions (§6) |

Useful commands:

```sh
adb devices -l                              # what is attached
adb logcat -c && adb logcat -s MicPipeline Brain LiveSession AudioOut MainActivity
adb uninstall com.acmqu.acmo                # clean slate, wipes its settings
adb shell dumpsys package com.acmqu.acmo | grep versionName
```

**Do not hand the built APK to anyone** — the Gemini key is compiled into it.
