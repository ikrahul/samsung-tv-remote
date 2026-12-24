# TV Remote for Samsung TVs

Your phone as the remote for your Samsung TV. Three looks, real typing, no account, no ads, no analytics.

[![Latest version](https://img.shields.io/github/v/release/ikrahul/samsung-tv-remote?label=download&color=1a73e8)](https://github.com/ikrahul/samsung-tv-remote/releases/latest)
![Android 11+](https://img.shields.io/badge/Android-11%2B-34a853)
[![MIT licence](https://img.shields.io/badge/licence-MIT-lightgrey)](LICENSE)

![The three looks: One UI, Smart Remote and Swipe](docs/screenshots/looks.jpg)

**[Download the app](https://github.com/ikrahul/samsung-tv-remote/releases/latest)** (about 130 KB), or use it [from a browser](#in-a-browser).

## What it does

- **Every key of the real remote**: arrows, volume, channels, numbers, playback, colour keys, Input, Guide, and Power, also to wake the TV up.
- **Three looks, switchable at any time**: *One UI* (light, dark, or like your phone), *Smart Remote* (laid out like Samsung's own, white or
  black) and *Swipe* (a touch surface for dark rooms).
- **Type on your phone's keyboard**, even in apps that draw their own keyboard on the TV: YouTube, Netflix, Prime Video, Couch TV and Hotstar.
- **Open apps with one tap**, and see which one is on the TV.
- **The phone's volume buttons** change the TV's volume while the app is open.
- **Pair once.** It asks the TV for permission one time per Wi-Fi and then remembers. It finds the TV again if its address changes.
- **Presses don't get lost.** The app checks that the TV is really there before it sends, and says plainly what's going on if it isn't.
- **Updates itself** from this page's releases. You can turn that off.

![Typing, apps, more keys, and the TV switched off](docs/screenshots/screens.jpg)

## Install

1. On your phone, open the [latest release](https://github.com/ikrahul/samsung-tv-remote/releases/latest) and download the `.apk` file.
2. Open it. Android asks once whether your browser or file manager may install apps; allow it.
   (Samsung phones: if it's blocked, switch off *Settings > Security and privacy > Auto Blocker* while you install.)
3. Open **TV Remote** with the TV switched on and the phone on the same Wi-Fi. It finds the TV by itself.
4. Tap **Pair**, then choose **Allow** on the TV within 30 seconds. No remote at hand? Use the button on the TV itself.

Needs Android 11 or newer. Built for and tested on a Samsung BU8000 (2022). It uses the remote-control interface of Samsung's Tizen TVs, so
other models from recent years should work too; [tell me](https://github.com/ikrahul/samsung-tv-remote/issues) how yours does.

**To switch looks**, tap the TV's name at the top.

![Light and dark, and the page where you choose](docs/screenshots/choose.jpg)

## Privacy

The app has no server, no account, no ads, no analytics and no trackers. It talks to two places:

| Where | What for |
|---|---|
| **Your TV**, inside your own Wi-Fi | Everything the remote does |
| **GitHub** | Looking for a new version of the app and downloading it. Nothing about you, your phone or your TV is sent; like any website, GitHub sees your internet address. Turn off *Update automatically* and it doesn't happen. |

What it remembers (the TV's address, the pairing key, your look) stays on your phone. The connection log in settings stays there too, unless
you share it yourself; it never contains what you typed or pressed. Android permissions: network and Wi-Fi state, and installing its own updates.

## Updates

The app looks for a new release here when you open it, at most every few hours. The first time, Android asks you to allow updates from this
app. After that, on Android 12 and newer, updates install by themselves when you leave the app; on Android 11 you confirm each one. Every
download is checked against its checksum, and Android only accepts updates signed with the same key as the app you have.

## Typing

One text box on the **Type** page. Open the app's search on the TV, then type on the phone.

| On the TV | How it knows | Search starts with | Enter on the phone |
|---|---|---|---|
| YouTube | by itself | **A** highlighted | runs the search |
| Netflix, Prime Video | by itself | **a** highlighted | results are live |
| Couch TV | tap its name | **q** highlighted | results are live |
| Hotstar | tap its name | **A** highlighted | results are live |
| Anything with the TV's own keyboard | by itself | | submits |

If you move the highlight yourself, put it back on the first key and tap **Start**. An app update can change its keyboard; if letters go wrong,
please [open an issue](https://github.com/ikrahul/samsung-tv-remote/issues) with a photo of it.

## If something doesn't work

- **It asks for permission on another Wi-Fi.** Phones use a different hardware address on every Wi-Fi, so to the TV yours is a new phone there.
  Allow it once on each.
- **Power doesn't turn the TV on.** Switch on *Power On with Mobile* in the TV's network settings.
- **It doesn't find the TV.** Phone and TV must be on the same network; guest Wi-Fis often keep devices apart. You can type the TV's address in
  the app's settings.
- **Anything else:** settings > *Share connection log*, and add it to an [issue](https://github.com/ikrahul/samsung-tv-remote/issues).

## In a browser

The same remote as a small web server, for a computer or a Raspberry Pi. Python 3 is all it needs.

```bash
git clone https://github.com/ikrahul/samsung-tv-remote && cd samsung-tv-remote
python3 server/tvremote.py discover     # find your TV
python3 server/tvremote.py              # then open http://localhost:8765
python3 server/tvremote.py --lan        # other devices on your Wi-Fi may use it too
python3 server/tvremote.py key KEY_MUTE # or press a key from a script
```

## For developers

No Gradle, no dependencies: plain Java and one web page, built in a few seconds.

```
ui/        the page: all three looks, shared by the app and the web server
android/   the app; its core (src/app/tvremote/core) is plain Java and runs on any computer
server/    the web server
tests/     everything against a simulated TV, never a real one
docs/      how it works
```

```bash
export ANDROID_HOME=~/Android/Sdk   # platform 35 and build-tools
./android/build.sh                  # android/build/TVRemote-<version>.apk
./tests/run.sh quick                # 2 minutes; without "quick" about 25
./release.sh 2.4.0                  # maintainers: test, build, sign, publish
```

[How it works](docs/how-it-works.md) explains the TV's interface, pairing, and the on-screen keyboards. Issues and pull requests are welcome,
above all keyboards of other apps and reports from other TV models.

## Credits and licence

Made by **[Rahul Ban](https://github.com/ikrahul)**. Open source under the [MIT licence](LICENSE).

This is an independent project, not made or endorsed by Samsung. Samsung, One UI, Netflix, YouTube, Prime Video and all other names and logos
belong to their owners. The app icons only show what a button opens and [aren't covered by the licence](ui/icons/README.md).
