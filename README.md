# FamilyLocator

Android application with parent and child modules for location sharing and live, one-way intercom.

The intercom streams microphone audio in real time and does not save recordings.

## Modules

- `parent-app` — parent application
- `child-app` — child device application
- `shared` — shared models and Firebase protocol
- `functions` — Firebase Functions source

## Local setup

1. Add your own `google-services.json` to `parent-app/` and `child-app/`.
2. Configure Firebase credentials and local Android SDK settings.
3. Build with `gradlew.bat assembleDebug`.
