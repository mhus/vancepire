import '@/platform/bootWeb';
import { createApp } from 'vue';
import { createPinia } from 'pinia';
import { ensureAuthenticated } from '@/platform/ensureAuthenticatedWeb';
import SettingsApp from './SettingsApp.vue';
import { registerBuiltInKinds } from '@/document/builtInKinds';
import { i18n } from '@/i18n';
import '@/style/app.css';
// Fonts outside the Tailwind entry: Vite has to see the file at its own
// path to resolve the relative font URLs.
import '@vance/components/fonts.css';

await ensureAuthenticated();
// The kind registry carries the settings-doc contributions (settingsProvider);
// the Settings page reads only that metadata — a provider's view components
// stay behind their async imports and are never fetched here.
registerBuiltInKinds();
createApp(SettingsApp).use(i18n).use(createPinia()).mount('#app');
