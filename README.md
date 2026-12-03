# Mascot robot — ACMO

ACMO is the mascot robot of the ACM student chapter at Qatar University: a
tablet for a face on a small two-wheeled chassis. Say its name and it looks up,
listens, and talks back — with a face that acts out every sentence.

```
        ┌──────────────── tablet: Redmi Pad 2 ────────────────────┐
        │  ACMO face app (Kotlin)                                 │
        │  "hey ACMO" ─▶ Gemini Live writes the answer ─▶         │
        │  ElevenLabs v3 speaks it ─▶ face + voice                │
        └───────────────────────┬─────────────────────────────────┘
                                │  USB-C: face words + the board's power
        ┌───────────────────────┴───── chassis ───────────────────┐
        │  Arduino UNO R4 WiFi ── L298N ── two 12 V motors        │
        │  buck converter ── Hitec HS-685MG head servo            │
        │  LiPo 4S 14.8 V 2800 mAh powers the L298N and the buck  │
        └─────────────────────────────────────────────────────────┘
```

Both halves live in this one repository, [acm-qu/mascot-robot](https://github.com/acm-qu/mascot-robot).
They were two repositories until December 2026; `mascot-robot-hardware` and
`mascot-robot-software` are archived, and their full history is here.

| Half | What it is |
| --- | --- |
| `hardware/` | Arduino firmware for the board that drives the wheels and the head servo |
| `software/` | The Android app that is the face, plus the `remote/` operator console |
| `acmo.conf` | The face app's prompts, models, voice and defaults: edit, rebuild, reinstall |

They are independent today: the face talks to Gemini, the wheels are driven
from a browser (or `curl`) on the ESP32's own network. The firmware already
exposes named moves (`/move?name=spin_right&ms=800`), which is the hook for the
face app to make the robot move when it feels like it.

The face also takes lines from a laptop: `software/remote` is a small web
console where someone types what ACMO should say, picks a face, and the tablet
says it in an ElevenLabs voice — streamed, so it starts within about half a
second.

## Getting started

```sh
git clone https://github.com/acm-qu/mascot-robot.git
```

**Wheels** — open `hardware/wheel-control/wheel-control.ino` in the Arduino IDE
(board *DOIT ESP32 DEVKIT V1*, upload speed 115200), upload, join the
`mascot-robot` Wi-Fi and open `http://192.168.4.1`. Everything else — wiring,
the math, the safety model, the HTTP API — is in
[`hardware/wheel-control/README.md`](hardware/wheel-control/README.md).

**Face** — open `software/` in Android Studio, put a Gemini key in
`software/local.properties` (`GEMINI_API_KEY=…`), build and install on the
tablet. Details, the reply format and tuning are in
[`software/README.md`](software/README.md).

## Layout

```
mascot-robot/
├── acmo.conf                         the face app's prompts, models, voice and defaults
├── LICENSE                           MIT
│
├── hardware/                         
│   ├── docs/                         board photos
│   └── wheel-control/                one Arduino sketch = one folder
│       ├── wheel-control.ino         the file you open and upload: shared globals, setup(), loop(), failsafe
│       ├── config.h                  pins, tuning, Wi-Fi credentials -- the only file to edit
│       ├── mixing.ino                stick position -> two wheel speeds (deadzone, arcade mix, PWM, slew)
│       ├── moves.ino                 named moves: forward, spin_right, slight_left, ... one row each
│       ├── web.ino                   the access point and the HTTP routes
│       ├── page.h                    the joystick web page, compiled into flash
│       ├── wheels.ino                the two H-bridges: the only code that touches a pin
│       └── README.md
│
└── software/                         
    ├── remote/                       the operator's console: a Next.js page; type a line, ACMO says it
    ├── app/src/main/java/com/acmqu/acmo/
    │   ├── MainActivity.kt           the one screen: kiosk mode, mic permission, tap gestures
    │   ├── Brain.kt                  state machine: IDLE -> LISTENING -> THINKING -> SPEAKING -> IDLE
    │   ├── face/                     FaceView (Canvas), Expression (the 8 faces), FaceTheme
    │   ├── voice/                    MicPipeline (wake word + mic stream), WakeWord, ElevenLabs, AudioOut, Speaker (TTS)
    │   ├── gemini/                   LiveSession (the Gemini Live WebSocket), LiveMessage, Personality
    │   └── settings/                 Settings (prefs) and the SettingsPanel card
    ├── app/src/main/res/             layouts, the JetBrains Mono font, colours, launcher icon
    ├── app/src/main/assets/model-en-us/   the Vosk wake-word model, downloaded at build time
    ├── app/src/test/                 unit tests
    ├── app/build.gradle.kts          API key -> BuildConfig; the model download task
    └── README.md
```

## How a conversation happens

1. **Idle.** The face blinks and glances around. A Vosk recogniser on the
   tablet listens for "ACMO" — strictly, for the sound-alikes its small
   vocabulary can produce — with a grammar that ignores everything else.
2. **Wake.** The face goes *excited* and the same microphone stream goes live
   to **Gemini Live** (`gemini-3.8-live`, over a WebSocket). There is no
   separate transcription step: Gemini hears the audio itself and decides you
   have finished after 0.8 s of quiet.
3. **Think.** Gemini writes its whole answer as text and hands it over in one
   `say` tool call, with one feeling per sentence chosen from the face's eight
   expressions. It makes no audio of its own.
4. **Speak.** ElevenLabs `eleven_v3` speaks the answer in ACMO's voice. As each
   sentence starts playing, the face changes and the feeling goes over USB to
   the wheel board, which moves the head and wheels; the mouth follows the
   sound. The conversation is remembered for a few minutes.

Prompts, models, voice and timings are all set in [`acmo.conf`](acmo.conf).

## License

MIT, for this workspace and both halves — see the `LICENSE` in each.
