# How it works

## Talking to the TV

Samsung's Tizen TVs offer three things on the local network:

| Port | What | Used for |
|---|---|---|
| 8002 | WebSocket over TLS (self-signed), `/api/v2/channels/samsung.remote.control` | pairing, keys (`SendRemoteKey`), text (`SendInputString`) |
| 8001 | HTTP, `/api/v2/` | name, model, on/standby, opening apps, which app is visible |
| 9197 | UPnP `RenderingControl` | reading the volume (never setting it) |

A TV that is fully off is woken with a Wake-on-LAN packet. It is found with SSDP, or else by asking every address in the local network.

Measured on a BU8000: a known phone is accepted in 0.3-1.7 s (up to 3 s when the TV is busy), a ping returns in about 10 ms, and the TV drops
a client that is silent for about 20 s.

## Pairing: allow once, never again

The TV shows a permission question for every connection it doesn't recognise, and hands out a key when it's allowed. The rules, in
`android/.../core/Tv.java` and `server/tvremote.py`:

- **An accepted key is trusted.** Trouble with it (a slow, busy or starting TV, a phone that was asleep) is a connection problem and is
  retried. It is never shown as "pair again".
- **"Not accepted" needs evidence**: a no after the question had time to be seen (10 s), six quick ones in a row, or two long silences. Time
  the phone spent asleep doesn't count.
- **One key per Wi-Fi.** The TV ties a key to the phone's network identity, and phones use a different hardware address on each Wi-Fi: the
  same key that works on one gets the question on another. Keys are stored with the phone's address and the Wi-Fi's band and chosen by them.
- **One request at a time**, open until it's answered, so that Allow always lands. The question disappears after 30 s.
- After a real refusal only the Pair button asks again (or opening the app again after a minute).

## Presses

One thread looks after the connection; the screen only reads its result. A press waits up to 7 s for the link. If the TV has been quiet for
2.5 s, the app pings it first, because a dead link accepts writes happily. Presses go out one at a time in order, and when one fails, those
waiting behind it fail with it, so nothing reaches the TV long after you tapped.

Android freezes apps in the background, so the app says goodbye to the TV shortly after it leaves the screen and reconnects when it returns.

## Typing into apps with their own keyboard

YouTube and most streaming apps ignore the TV's text command and draw their own keyboard. There the app does what you would do: it moves the
highlight to each key and presses OK. Each keyboard is a small graph (`Typer.java`, `OnScreenTyper` in the server) of keys and where each arrow leads;
the shortest way is looked up for every letter. The maps were checked on a real TV.

The TV can't report where the highlight is, so typing starts on a fresh search and stops as soon as you press an arrow yourself.

To add a keyboard: describe it in both places, add a simulated one to `tests/keyboards.py` (written from observation, not copied from the
map), and run `tests/test_typer.py` and `tests/TyperTest.java`.

## Updates

`core/Updates.java` asks GitHub for the latest release, compares versions, downloads the APK and checks size and SHA-256.
`Updater.java` checks that the file is a newer version of this very app with the same signature, and hands it to Android's package installer.
From Android 12 on, an app may update itself without a question once it's allowed to install apps. It installs a few seconds after leaving the
screen, so the remote never closes under your finger.
