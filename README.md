# Phone Whisperer

Tell your Android phone what to do, in any app: "open Spotify", "turn on dark mode",
"hide all chats I haven't opened in over a year". A floating ✦ bubble sits over every app. You type or
say a command, and Phone Whisperer reads the screen and taps, types and scrolls for you.

It always shows the plan and waits for your tap before anything that sends, posts, buys or deletes.

## What's in here

| Folder | What it is |
|---|---|
| `app/` | The Android app (plain Java, no Gradle). |
| `train/` | The Colab notebook that trains the phone's AI and benchmarks it. See `train/README.md`. |
| `build.sh` | Builds the APK on Linux with Debian packages, no Android SDK needed. |
| `tools/` | Build helpers. |

## How it works

- **Accessibility service:** reads the on-screen elements of the app in front and performs taps, swipes and typing.
- **Three ways to get things done, tried in order:**
  1. **Shortcuts you taught it.** Tap **Teach me**, do the task once, and it records your taps with what was on
     screen. If your task picked a row in a list (one chat, one email), it offers to do the same to other rows and
     shows you the list with checkboxes first (chips for "older than 1 year" and so on). Replays need no AI.
  2. **Quick commands** that need no AI: open an app, back, home, flashlight, alarms, timers, volume, screenshots,
     "search X on Y", "tap X", "type X".
  3. **The AI planner** for everything else. It looks at the screen, picks one action at a time, and stops to ask
     you before anything risky. A taught shortcut that resembles the command is shown to it as an example.
- **Brains:** a small model that runs on the phone (Qwen2.5 0.5B Instruct in ONNX, about 500 MB download, free and
  private), or your own API key (Gemini and Groq have free tiers; Anthropic, OpenRouter, or Ollama on your PC also work).
- **Training data:** every run is logged with the screen, the action, and a score (your 👍/👎, else automatic checks).
  **Export** writes `phone_whisperer_runs.jsonl` to Downloads for the notebook's round 2.

## Install

1. Download `PhoneWhisperer.apk` (from the Actions tab: latest run, *PhoneWhisperer-apk*) and open it on the phone.
   Allow installing from your browser or Files app when Android asks.
2. Open Phone Whisperer and tap **Accessibility settings**, then turn on Phone Whisperer.
   On Android 13 and newer the switch may be greyed out: open **App info**, tap **⋮ > Allow restricted settings**, and try again.
3. Pick a brain: tap **Download** for the phone model (use Wi-Fi), or add an API key.
4. Tap the ✦ bubble in any app.

The app needs an arm64 phone (nearly every phone from the last several years) and Android 10 or newer.

## Build

```
sudo apt-get install -y aapt dalvik-exchange zipalign apksigner openjdk-17-jdk-headless unzip zip curl
./build.sh
```

The APK lands in `dist/`. GitHub Actions runs the same script on every push. To sign CI builds with your own key
(so new versions install over old ones), add the secrets `KEYSTORE_B64` (base64 of a .jks with alias `pw`) and
`KEYSTORE_PASS`.

The build uses ONNX Runtime 1.20.0, the last release whose Java side targets Java 8; `tools/patch_ort.py`
rewrites its four lambdas so the old `dx` dexer can process it.
