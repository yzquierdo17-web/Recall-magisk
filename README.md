# Recall — call recorder for rooted Android

Records both sides of every phone call automatically. Works on rooted phones
(Magisk) running Android 10 or newer: Pixel 11 Pro XL, Moto G Power, and others.

## How it works

Android blocks normal apps from recording call audio. Recall gets around this
by installing itself as a **privileged system app** through a Magisk module,
which grants it two system permissions:

- `CAPTURE_AUDIO_OUTPUT`: lets it read the `VOICE_CALL` audio source (both sides of the call)
- `CONTROL_INCALL_EXPERIENCE`: lets Telecom tell it when calls start and end

It runs alongside your normal dialer; it doesn't replace it.

## Build

Push this folder to a GitHub repo. The **Build Recall** action runs on every
push and produces two downloads under the run's *Artifacts*:

- `Recall-magisk.zip`: the module to flash
- `Recall-apk`: the bare APK (for updates)

Or open the folder in Android Studio and build `app` normally.

## Install

1. Download `Recall-magisk.zip` to your phone (unzip the GitHub artifact wrapper first).
2. Magisk → Modules → *Install from storage* → pick the zip.
3. Reboot.
4. Open Recall and tap **Grant permissions** (microphone, contacts, notifications).
5. The status card should say **Ready to record calls**. Make a test call.

Updates: install the new APK normally (`adb install -r` or tap it). It updates
the system app in place as long as it's signed with the same key.

## Features

- Auto-records when a call connects, saves when it ends
- Modes: all calls, unknown numbers only, or contacts only
- Contact names, call direction, date and duration
- Search, play, share and delete
- Notification while recording; a notification explaining any failure
- Files: AAC `.m4a` (64 kbps mono) in `Android/data/io.github.yzquierdo17.recall/files/recordings`

## Troubleshooting

- **"Not installed as a system app"**: the module isn't active. Check that it's
  enabled in Magisk and that you rebooted.
- **Recording is silent or one-sided**: some phone vendors route call audio
  differently. Check `adb logcat -s CallRecorder RecallService` and see which
  sample rate opened.
- **Nothing happens on calls**: make sure auto-record is on and the mode
  matches the caller (for example, "Contacts only" skips unknown numbers).

## Legal

Recording laws differ by place. Some US states, including California and Florida,
require every person on the call to agree. Tell people when you're recording.
