// vue-i18n setup for the Vance Web-UI.
//
// The i18n instance is a singleton — every entry's `main.ts` installs it. The
// UI ships in English only; the strings still live in `en.ts` behind keys.

import { createI18n, type I18n } from 'vue-i18n';
import type { App } from 'vue';
import en from './en';

const i18n: I18n<
  { en: typeof en },
  Record<string, never>,
  Record<string, never>,
  string,
  false
> = createI18n({
  // Vue 3 composition-API mode — `legacy: false` enables `useI18n()`
  // in `<script setup>` and the global `$t` function.
  legacy: false,
  globalInjection: true,
  locale: 'en',
  fallbackLocale: 'en',
  messages: { en },
  // Suppress the warning per missing key — fallback is intentional.
  silentTranslationWarn: true,
  silentFallbackWarn: true,
  missingWarn: false,
  fallbackWarn: false,
});

/** Install on the given Vue app. Call before {@code app.mount()}. */
export function installI18n(app: App): void {
  app.use(i18n);
}

export { i18n };
