# Pepsi Man Mobile — Android starter

This repository now includes an initial Android application shell alongside the existing SwanStation core source.

## Included
- Native Android UI in landscape orientation.
- File pickers for a user-provided PS1 BIOS and game image.
- Persisted document URI permissions and saved selections.
- GitHub Actions workflow that builds a debug APK and uploads it as an artifact.

## Important status
This is **UI/build scaffolding only**. It does not yet include or link the SwanStation Libretro core, so the Play button intentionally shows a notice instead of pretending to emulate a game.

No BIOS or game image is included. Select files that you are legally entitled to use.

## Build
The workflow uses JDK 17, Android SDK, Gradle 8.9-compatible Android Gradle Plugin 8.7.3, and runs `gradle :app:assembleDebug`.
