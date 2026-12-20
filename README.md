# LibreTranslate for Android

An Android translation client for the hosted LibreTranslate service at `https://libretranslate.com`. The app is written in Kotlin and uses Jetpack Compose with Material 3.

## Features

- Translate text between languages supported by the service
- Detect the source language automatically
- Filter target languages by supported translation pairs
- Swap source and target languages
- Copy translated text
- Localized interface in English, German, Spanish, French, Russian, and Ukrainian
- Retrieve the service session secret at runtime; no API key is configured in the app

## Network behavior

The app requests supported languages and uses the service's web session flow for translation. Translation requests are sent as multipart form data over HTTPS. The service controls availability, supported language pairs, and any access limits.
