import '@/platform/bootWeb';
import { createApp } from 'vue';
import { createPinia } from 'pinia';
import { ensureAuthenticated } from '@/platform/ensureAuthenticatedWeb';
import ConnectedAccountsApp from './ConnectedAccountsApp.vue';
import { i18n } from '@/i18n';
import '@/style/app.css';
// Fonts outside the Tailwind entry: Vite has to see the file at its own
// path to resolve the relative font URLs.
import '@vance/components/fonts.css';

await ensureAuthenticated();
createApp(ConnectedAccountsApp).use(i18n).use(createPinia()).mount('#app');
