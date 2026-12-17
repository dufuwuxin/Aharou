<p align="center">
  <h1 align="center">Codebench</h1>
  <p align="center">
    Android coding workbench · Projects, AI sessions, editor, Git & terminal
    <br />
    <a href="README.md">中文</a> · <a href="README.en.md">English</a>
  </p>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="License GPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Platform-Android-green.svg" alt="Android" />
  <img src="https://img.shields.io/badge/Language-Kotlin-purple.svg" alt="Kotlin" />
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4.svg" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/MinSDK-26-orange.svg" alt="Min SDK 26 (Android 8.0)" />
  <a href="https://github.com/dufuwuxin/Aharou/releases"><img src="https://img.shields.io/github/v/release/dufuwuxin/Aharou?display_name=tag&include_prereleases" alt="Latest Release" /></a>
  <a href="https://github.com/dufuwuxin/Aharou/releases"><img src="https://img.shields.io/github/downloads/dufuwuxin/Aharou/total" alt="Downloads" /></a>
</p>

---

## Download

- Get the latest ARM64 package from [Codebench Releases](https://github.com/dufuwuxin/Aharou/releases/latest), allow installation from this source, then install.
- The built-in Linux environment initializes automatically on first launch.
- Bring your own models and keys — no built-in model, no provider lock-in.

## About

Codebench is an Android coding workbench. Projects, AI sessions, the editor, Git and terminal share one workspace. Code and credentials stay on-device by default; connect over SSH when remote development is needed.

## Features

- 🗨️ **AI chat** — multiple providers / models, Markdown, images, reasoning display
- 🐧 **Built-in Linux** — Alpine (PRoot) + multi-tab terminal; custom images and host mounts supported
- 🌐 **Browser panel** — built-in browser the agent can drive
- 📁 **Sandbox files** — file browser & previews (image / text / Markdown / audio / video / PDF / APK / archive)
- 🖥️ **Mini screen** — live tool visualization: terminal output, page snapshots, shadow-screen stream
- 🪟 **Shadow screen** — a headless virtual display: the agent runs and drives apps on an invisible screen without disturbing your phone
- ⚙️ **Config channel** — the agent can change its own settings; every write needs your confirmation, fully audited and revertible
- 🦊 **Personality (SOUL.md)** — name / icon / language / persona text, effective immediately in chat
- 🔌 **Shizuku support** — the agent can run system-level commands and read other apps' private directories through Shizuku, no root needed
- 🔑 **Environment variables** — encrypted at rest, injected into every command and terminal inside the container
- 🗄️ **Storage management** — usage by category, one-tap cleanup
- 🧩 **And more** — MCP, skills, sub-agents, themes & backgrounds…

## Screenshots

| Chat | Settings | Environment |
| :---: | :---: | :---: |
| ![Chat](docs/screenshots/aharou-chat.png) | ![Settings](docs/screenshots/aharou-settings.png) | ![Environment](docs/screenshots/aharou-tools.png) |

## Build

Run from the repository root after obtaining one-time local build authorization in `.aharou/build-allowed`:

```sh
./app/gradlew -p app :app:assembleArmsoloDebug
```

## License

- Released under [GPL-3.0](../LICENSE).
- This project continues GPLv3-licensed upstream code. Copyright and attribution details remain in [LICENSE](../LICENSE) and bundled NOTICE files.
- This project uses several open-source components; their copyright and license notices are preserved in [LICENSE](../LICENSE) and the related NOTICE files.

## Feedback

- **Contributions**: open a pull request to the [Codebench GitHub repository](https://github.com/dufuwuxin/Aharou/pulls).
