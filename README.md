# <img src="src/main/resources/assets/craftpip/icon.png" width="40" height="40" alt="CraftPiP icon" align="absmiddle" /> CraftPiP

A standalone, client-side Picture-in-Picture YouTube player for **Minecraft 26.2 (Fabric)**. Works in singleplayer and on any multiplayer server without a browser open.

![Picture-in-Picture during gameplay](docs/screenshots/01-gameplay-pip.png)

## Features

- **Vanilla Minecraft UI**: Drawn with Minecraft's 9-sliced frames, custom 9x9 pixel-art controls, hover tooltips, and automatic dodging for potion icons, scoreboards, and F3.
- **Standalone in-game playback**: Search YouTube, paste URLs or playlists, and watch inside Minecraft with no browser extension required. On Windows, macOS, and Linux, any missing media tools (`yt-dlp` and `ffmpeg`) install in one click from the mod menu.
- **Interactive overlay**: Click-through during gameplay. Hover in any menu to drag, resize down to `64px`, scrub with timestamp and chapter tooltips, scroll volume, or switch between **Theater Mode** and an **Audio-Only bar** without interrupting audio.
- **Built-in extras**: Toggleable SponsorBlock auto-skip, YouTube chapters on the scrubber, native pixel-font captions (`CC`), loop, speed controls, auto-aspect for Shorts, Minecraft music ducking, queue reordering, session resume, optional browser tab handoff, and Mod Menu integration.

## Screenshots

| Hover controls and scrubber | In-game YouTube search |
| --- | --- |
| ![Hover controls and scrubber](docs/screenshots/02-hover-controls.png) | ![In-game YouTube search](docs/screenshots/03-search-menu.png) |

| Theater Mode | Audio-Only bar |
| --- | --- |
| ![Theater Mode](docs/screenshots/04-theater-mode.png) | ![Audio-Only bar](docs/screenshots/05-audio-only-bar.png) |

![Settings](docs/screenshots/06-settings.png)

## Controls

- `Y`: Open the YouTube PiP menu (also available from the Pause menu or `/pip`)
- `]`: Play or pause
- `[`: Show or hide the overlay
- `'`: Toggle Theater Mode
- `;`: Toggle the Audio-Only bar
- `\`: Pull the active YouTube tab from your browser (optional, Linux MPRIS)

## Requirements

- Minecraft `26.2`
- Fabric Loader `>=0.19.0`
- Fabric API
- Java `25+`
- Mod Menu (optional)

## External media tools and network access

CraftPiP does not bundle `yt-dlp` or `ffmpeg` in the mod JAR and downloads nothing on game startup. If `yt-dlp` and `ffmpeg` are already installed on your system, CraftPiP uses them automatically. Otherwise, clicking **Install Engine** (or playing a video for the first time) downloads official release binaries into `config/craftpip/bin/`:

- `yt-dlp` from `yt-dlp/yt-dlp` releases on GitHub
- `ffmpeg` from `BtbN/FFmpeg-Builds` (Linux x64/ARM64, Windows ARM64) or `eugeneware/ffmpeg-static` (Windows x64, macOS) releases on GitHub

When SponsorBlock is enabled in settings, CraftPiP queries the public `sponsor.ajay.app` API for segment timestamps.

## Optional browser companion

An optional WebExtension for Chromium and Firefox lives in [browser-extension/](browser-extension/). It adds a PiP button to YouTube's player that sends the video to Minecraft at the current timestamp, and it reports your open YouTube tab so `\` can pull it on any OS. It talks to the mod over `127.0.0.1:25580` and is not required for normal in-game playback.

The local bridge only answers requests addressed to `127.0.0.1` or `localhost` that come from YouTube, a browser extension, or a non-browser client such as `curl`. Other websites cannot control the player.

## Building from source

```bash
./gradlew build
```

The built mod JAR is written to `build/libs/craftpip-<version>.jar`.

## License

WTFPL. See [LICENSE](LICENSE).
