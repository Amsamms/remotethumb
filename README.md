# RemoteThumb

[![tests](https://github.com/amsamms/remotethumb/actions/workflows/tests.yml/badge.svg)](https://github.com/amsamms/remotethumb/actions/workflows/tests.yml)
[![release](https://img.shields.io/github/v/release/amsamms/remotethumb)](https://github.com/amsamms/remotethumb/releases)
[![license: MIT](https://img.shields.io/badge/license-MIT-blue)](LICENSE)

Let Claude Code, or any AI agent that can run a shell command, use your real Android phone from anywhere. No USB cable, no root.

![Claude Code writes a memory card game, opens it on the phone and wins it by tapping the cards](docs/demo.gif)

*The whole request: "Make me a memory card game with emoji, open it on my phone, and beat it." A real session on an emulator,
sped up. Claude also had a short note with the page address and the look of the game.*

```
$ rthumb open Clock
opened app com.android.deskclock
--- screen now ---
== app: com.android.deskclock ==
[0] FrameLayout C (Alarm) @108,2148
...
$ rthumb tap "Alarm"
$ rthumb confirm "Set an alarm for 07:00?"
yes
```

The agent gets the screen as a short numbered text list, acts on a number, and gets the new screen back. It only needs a
screenshot when the text is not enough.

> **Read this first.** An agent connected to this app can see your screen, tap, type, and (if you allow it) read your SMS
> and notifications. That includes one-time codes, private chats and any app you leave open. Use it only with your own
> phone and your own server, and read [SECURITY.md](SECURITY.md).

## Things to ask

- "Open the page I just built on my phone, tap through it, and fix what looks wrong."
- "Run the tests. When they finish, tell me the result on my phone."
- "Read my last five texts and tell me which ones need an answer."
- "Turn on dark mode and set the screen to switch off after two minutes."
- "Write a reply to the last message. Ask me on the phone before you send it."

## How it works

```
Android app  -- one WebSocket, opened by the phone -->  hub.py on your computer or server  <-- HTTP --  rthumb <-- your agent
```

- `android/`: the app. Kotlin, one dependency (OkHttp). It uses Android's Accessibility service to read and tap.
- `server/hub.py`: a small relay (Python, aiohttp). It stores nothing except its token.
- `bin/rthumb`: the command your agent runs. One file, Python standard library only.
- `skills/remotethumb/SKILL.md`: instructions and safety rules for Claude Code.

There is no cloud service and no account. The phone connects out to your hub, so it works on mobile data too.

## What you need

- An Android phone with Android 12 or newer
- A computer or server with Python 3.8 or newer that runs the hub
- For use without a cable: an https address for the hub (Tailscale is the easy way, see step 4)
- Only if you want to build the app yourself: JDK 17 and the Android SDK (platform 35)

## Setup

### 1. Start the hub

```bash
git clone https://github.com/amsamms/remotethumb ~/remotethumb
cd ~/remotethumb
python3 -m venv venv
venv/bin/pip install -r server/requirements.txt
venv/bin/python server/hub.py
```

The first start makes a random token in `~/.config/remotethumb/token`. To keep the hub running, see
`server/remotethumb-hub.service`.

### 2. Install the app

Download `RemoteThumb-0.1.0.apk` from the [Releases page](https://github.com/amsamms/remotethumb/releases) on the phone and
open it. Android asks you to allow installing from your browser. The release page lists the file's SHA-256 checksum.

**Or build it yourself.** Turn on USB debugging on the phone, connect the cable, then:

```bash
cd ~/remotethumb/android
export ANDROID_HOME=~/Android/Sdk      # where your Android SDK is
./gradlew installDebug
```

### 3. Try it over the cable

No cable? Go to step 4 first, then come back for the app's **Setup**. With USB debugging on:

```bash
adb reverse tcp:8790 tcp:8790
```

In the app, set the server to `http://localhost:8790`, paste the token, and tap **Save and connect**. Then go through
**Setup** in the app. Only Accessibility is needed for seeing and tapping the screen; SMS and notification access are optional.

Some banking and payment apps will not run while Accessibility is on: see [below](#banking-and-payment-apps).

If Android says "Restricted setting", open the app's App info page, tap the three dots, choose "Allow restricted settings",
and try again.

```bash
bin/rthumb status
bin/rthumb screen
```

### 4. Go wireless

The hub listens on `127.0.0.1` only, and the app refuses plain http to any other address. Put https in front of it.

**Tailscale (recommended).** Install it on the computer and on the phone, then run `tailscale serve --bg 8790`. The hub is now
at `https://<computer>.<tailnet>.ts.net`, and only your own devices can reach it. Enter that address in the app.

**Any https reverse proxy** (Caddy, nginx, a tunnel) also works, as long as it passes WebSockets through. The hub is then open to
the internet and the token is the only lock, so prefer the first way.

To run `rthumb` on a different machine than the hub, copy the token to `~/.config/remotethumb/token` there, run
`chmod 600` on that file, and put the hub's https address in `~/.config/remotethumb/url`.

### 5. Connect your agent

**Claude Code:** this repo is also a plugin. It adds the `rthumb` command and the skill with the safety rules. Type in Claude Code:

```
/plugin marketplace add amsamms/remotethumb
/plugin install remotethumb@remotethumb
```

Prefer to do it by hand?

```bash
mkdir -p ~/.local/bin ~/.claude/skills
ln -s ~/remotethumb/bin/rthumb ~/.local/bin/rthumb
cp -r ~/remotethumb/skills/remotethumb ~/.claude/skills/
```

Then ask: "Open the Clock app on my phone and tell me which alarms are on."

Any other agent that can run shell commands works the same way: give it the text of `SKILL.md`.

## Commands

| Command | What it does |
|---|---|
| `screen`, `shot` | the screen as a numbered list, or as a picture |
| `tap`, `longtap`, `type`, `append`, `enter`, `scroll`, `swipe`, `key` | act on the screen |
| `open`, `url`, `settings`, `appinfo`, `apps` | open apps, links and settings pages |
| `confirm "question"` | ask you Yes or No on the phone and wait for the answer |
| `notify`, `speak`, `notes` | tell you something: notification, read aloud, or the saved list |
| `sms`, `notifs`, `clip`, `clip-set` | read messages and notifications, use the clipboard |
| `info`, `status`, `diag`, `wake`, `a11y`, `toast`, `vibrate` | phone state and small helpers |

`rthumb --help` explains each one.

## Banking and payment apps

Some apps refuse to open, or show a security warning, while **any** accessibility service is on. It is mostly banking,
wallet and payment apps, but others do it too. This is their own protection, and RemoteThumb does not try to get around it.

Android cannot turn accessibility off for just one app, so pause RemoteThumb while you use that app:

1. Tap the **RemoteThumb** tile in Quick Settings, or turn off **Accessibility** in the RemoteThumb app.
2. Close the banking app completely, then open it again.
3. When you are done, turn it back on the same way.

While it is paused the agent cannot see or touch the screen. If you gave the grant below, the agent is also able to end the
pause with `rthumb a11y on`; the skill tells it to do that only when you ask. To be certain, turn off **Allow agent access**
in the app: the phone then refuses every command. Notifications, Yes/No questions and the other commands still work during a
pause. That includes `sms` and `notifs`, so the agent can still read a one-time code from your bank if you gave that access.

Without the grant below, turning it back on opens Android's Accessibility page. With it, one tap is enough, and a pause
ends by itself after 15 minutes (you can change that in the app). Give it once over USB:

```bash
adb shell pm grant io.github.amsamms.remotethumb android.permission.WRITE_SECURE_SETTINGS
```

If the app still refuses, check whether another accessibility service is on, such as a password manager or a screen reader.

## Cautions

This is how the app works today. Know it before you install:

- **Messages can show on a locked phone.** What an agent sends with `notify` or `confirm` may be readable on the lock screen.
  `speak` reads its text aloud, also on a locked phone. To hide the text, choose "hide sensitive content" or turn off lock screen notifications for RemoteThumb in Android's settings.
- **Notifications are still collected while agent access is off.** If you gave notification access, the app keeps up to 80
  recent notifications in memory, also while **Allow agent access** is off. The agent cannot read them then, but it can when
  you turn access back on. To stop it, remove RemoteThumb's notification access in Android's settings.
- **An agent can end a pause.** With the `WRITE_SECURE_SETTINGS` grant, `rthumb a11y on` turns Accessibility back on. To stop
  the agent completely, turn off **Allow agent access**.

[SECURITY.md](SECURITY.md) has the longer list. Read it before you give SMS or notification access.

## Good to know

- **The phone goes offline when it sleeps?** Allow "Unrestricted battery" in Setup and keep "Never sleep" on.
  `rthumb diag` shows why the connection dropped.
- **Screens that block screenshots** (banking, some video apps) stay blocked. Some apps also hide their text.
- **Pages that cannot be read** (we saw it with Wi-Fi settings on Android 14): `screen` says so. Use `rthumb shot` to see the page.
- `rthumb` has no unlock command, but an agent that knows your PIN can type it on the lock screen. Never give it your PIN if
  you do not want that.

## Does it work on your phone?

So far it was tested on an Android 14 emulator.
[Send a phone report](https://github.com/amsamms/remotethumb/issues/new?template=phone-report.yml), good or bad: it takes a
minute and helps the next person.

## Tests

```bash
venv/bin/python -m unittest discover tests
```

## License

MIT. RemoteThumb is an independent project. It is not made, endorsed or sponsored by Anthropic or Google. "Claude" is a
trademark of Anthropic, and "Android" is a trademark of Google.
