# mijn.3park

[Nederlands](./LEESME.md)

<img src="https://raw.githubusercontent.com/pioug/google-play-badges/refs/heads/main/svg/en.svg" height="40em" href="https://play.google.com/apps/testing/com.watermarkhu.mijn3park">

<img src="store/icon.svg" alt="mijn.3park app icon" width="96" align="right"/>

An unofficial Android client for **[mijn.2park.nl](https://mijn.2park.nl)**, a
Dutch parking service. It lets you log in with your existing 2Park account,
pick a product, and turn parking on or off for a license plate, with a
persistent notification while parking is active.

## Features

- **Log in** with your mijn.2park.nl credentials (stored encrypted on-device).
- **Start / stop parking** for any plate, with an ongoing notification.
- **Park until you stop**: the app keeps parking active across midnight, or
  set an explicit end time.
- **Saved plates**: use plates saved on your 2Park account (with names), or
  remember your own locally; add, edit, and remove named plates in-app.
- **Permit (fixed-plate) products** are shown read-only and always-on.
- **Balance & top-up** for prepaid products (payment opens in your browser).
- **History & transactions**: browse past parking actions and balance changes.
- **Settings**: pick a default product and a light/dark/system theme.

## Screenshots

| Park | History | Transactions | Settings |
|---|---|---|---|
| <img src="store/screen_park.png" width="200" alt="Park"> | <img src="store/screen_history.png" width="200" alt="History"> | <img src="store/screen_transactions.png" width="200" alt="Transactions"> | <img src="store/screen_settings.png" width="200" alt="Settings"> |

## Tech

- Kotlin, coroutines, OkHttp, Material 3 (dynamic color).
- Talks directly to the undocumented mijn.2park.nl JSON endpoints (no backend
  of our own).
- Built with Gradle (Kotlin DSL); see `app/build.gradle.kts`.
- Minimum SDK 24 (Android 7.0).

See [`AGENTS.md`](AGENTS.md) for detailed notes on the 2Park API, its quirks,
and the app architecture.

## Disclaimer

> mijn.3park is an unofficial app and is not affiliated with mijn.2park.nl. It
> is a solo project, built because the official mijn.2park.nl interface is
> awkward to use. No data is sent to third parties. The app connects directly
> to mijn.2park.nl, and your details are kept only on this device.
