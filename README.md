# Reisefaden WebView (Android APK mit GPS-EXIF)

Minimale Android-WebView-Huelle, die `https://reisefaden.vercel.app/` laedt und beim Foto-Upload die unveraenderten Originaldateien **inkl. GPS-EXIF-Daten** ueber `MediaStore.setRequireOriginal(...)` an die WebApp durchreicht.

## APK ohne Android Studio bauen (GitHub Actions)

1. Erstelle auf GitHub ein neues (privates) Repository.
2. Entpacke dieses ZIP und pushe den Inhalt des Ordners (inkl. `.github/workflows/build.yml`) in den Branch `main`.
3. Oeffne auf GitHub den Tab **Actions** -> warte ca. 2-3 Minuten, bis **Build Android Debug APK** gruen ist.
4. Lade unten unter **Artifacts** die Datei `reisefaden-debug-apk` herunter, entpacke sie und installiere `app-debug.apk` auf deinem Handy.

## Wichtig beim ersten Start auf dem Handy

- Wenn Android nach **Fotos und Videos** fragt, waehle **Immer alle zulassen** (nicht nur "Auswaehlen"), damit die App ueber `MediaStore.setRequireOriginal` an die GPS-Tags herankommt.
