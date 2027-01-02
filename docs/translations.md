# Translating NOVA

NOVA is available in English, German and Russian. It follows the device language and falls back to English. On Android 13 and later, open Android Settings → Apps → NOVA → Language to set the language for NOVA alone. Older devices use the system preference list.

## Add a language

1. Copy the translatable entries from [values](../app/src/main/res/values) into matching files in `app/src/main/res/values-xx/`. Include `strings.xml`, the `extensions*.xml` catalogs and [widget.xml](../app/src/main/res/values/widget.xml). Replace `xx` with the Android language code. For a regional or script variant, use the BCP 47 resource form, for example `values-b+pt+BR`. Leave entries marked `translatable="false"` in the default file only.
2. Register the corresponding language tag in [locales_config.xml](../app/src/main/res/xml/locales_config.xml), for example `<locale android:name="pt-BR" />`. This list intentionally excludes languages provided only by libraries.
3. Keep the resource keys and numbered placeholders. You may reorder arguments such as `%1$s` and `%2$d`. Use `%%` for a literal percent in a formatted string. Escape apostrophes and quotes for Android and escape XML characters. A phrase should give translators enough context to choose word order.
4. Provide every plural category used by the target language, including `other`. See [the Russian catalog](../app/src/main/res/values-ru/strings.xml) for examples. The count used to select a form and the number inserted into the text are separate arguments of `getQuantityString`.
5. Run the tests and lint. Check the first-launch screen and demo on a small display with larger text. Check notifications, dialogs, TalkBack descriptions and the options in Settings. For right-to-left languages also check the direction of server names, addresses and numeric values.

```sh
./gradlew :app:testDirectDebugUnitTest :app:lintDirectDebug :app:assembleStoreDebug
```

The catalog test compares resource names, nonempty translations and format arguments with English. The Android tests cover German and Russian plural rules, number formatting and the first-launch UI, and check at larger text that buttons, tabs and dialogs are not cut off. A new locale with special grammatical rules should include a similar test.

## Preview a translation

Render the six demo screens into `build/screenshots/ru/` without replacing the English store images. Substitute another language tag for `ru` as needed.

```sh
./gradlew :app:testDirectDebugUnitTest -PnovaScreenshots -PnovaScreenshotLocale=ru
```

## Changing app text

Use Android resources in every language for new text. Read `LocalResources.current` during composition and capture the result for event handlers. Background code uses the application resources. Resolve text when needed so a later locale change can take effect. Keep server names, API permission identifiers, URLs, protocol strings, server-provided messages, logs and release notes in their original form. Never use translated labels as persisted identifiers.
