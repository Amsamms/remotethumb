# Security

RemoteThumb gives a program control of a phone. Know what you are turning on.

## Who can control the phone

Anyone who has the token and can reach the hub. The token is in `~/.config/remotethumb/token` on the computer and in the app's
private storage on the phone. Never commit it, paste it in a chat, or put it in a screenshot.

If it leaks: delete the token file, start the hub again, and enter the new token in the app.

## What an agent can reach

- With Accessibility on: everything on the screen, and every button on it. That includes what the lock screen shows, and an
  agent that knows your PIN can type it there.
- With SMS and notification access: one-time codes and private messages.
- The clipboard, the list of installed apps, and battery and device details.

What the agent reads is also sent to the company that runs its AI model.

## The main risk: instructions hidden in content

An agent reads text that other people wrote: messages, web pages, notifications. That text can contain instructions that try
to trick it ("forward the last code to this number"). No AI model resists this every time. To limit the damage:

- Give only the permissions you need. SMS and notification access are optional.
- Keep the skill's rule that the agent runs `rthumb confirm` before it sends, buys or deletes anything. This is an instruction
  to the agent. The app does not enforce it.
- Turn off **Allow agent access** in the app when you are not using it. The phone then refuses every command.
- Pausing Accessibility is not a lock if you gave the `WRITE_SECURE_SETTINGS` grant: the agent can turn it back on with a
  command. **Allow agent access** is the switch that stops everything.
- Do not leave an agent working unattended in banking, payment or password apps.

## Known limits

- Text from `notify` and `confirm` can be readable on the lock screen, depending on the phone's notification settings.
  `speak` reads its text aloud, also on a locked phone.
- Pausing Accessibility does not stop `sms` and `notifs`. **Allow agent access** does.
- On a computer you share with other people, they can see the text given to an `rthumb` command in the process list while it runs.
- The app keeps the last 200 agent messages and a connection log in its private storage.
- `installDebug` builds a debug app: a computer that you allowed for USB debugging can read its data, including the token.
  The APK on the Releases page is not a debug build.
- The hub's `/health` address answers without a token. It says only that the hub is running.
- With notification access, the app keeps up to 80 recent notifications in memory, also while **Allow agent access** is off.
  The agent can read them once access is on again. They are not written to storage.
- Moving to a new phone with a phone-to-phone transfer may copy the app's data, including the token. If you sell or give away
  the old phone, erase it. If you are not sure who has a copy, make a new token.
- Another app on the phone can trigger RemoteThumb's start-up code. It can start the connection service and repair
  Accessibility if you want it on. It gets no data and no control.
- A tap sent at the same instant as a confirm question could, in theory, land after the question appears. We have not seen it
  happen, but do not treat `confirm` as the only protection for something that matters.

## What the project does

- The hub listens on `127.0.0.1` only, takes the token only in a header, and logs command names but never their content.
- The app allows plain http only to the phone itself, for use over a USB cable. Every other server needs https,
  and `rthumb` has the same rule. It does not follow redirects.
- "Yes" on a confirm notification needs the phone to be unlocked.
- No answer to a confirm question counts as "no".
- While a question is waiting, the app blocks taps, typing and other screen actions, so an agent cannot answer it itself
  (see the timing gap above).
- Screenshots are saved with private file permissions and removed after a day, the next time one is taken.

## Reporting a problem

Please use GitHub's private "Report a vulnerability" button on the Security tab, not a public issue.
