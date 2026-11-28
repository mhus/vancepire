import { defineConfig, type Plugin } from 'vite';
import vue from '@vitejs/plugin-vue';
import { resolve } from 'node:path';

// Vite 8's native config loader no longer injects the CommonJS dir global —
// use the ESM equivalent (Node 20.11+, satisfied by Vite 8's Node 20.19+ floor).
const pkgDir = import.meta.dirname;

// One Rollup input per top-level HTML file. Add new editor HTMLs here as they
// are implemented — see specification/public/web-ui.md §3 for the full list.
//
// `index` is the workspace SHELL: cortex, chat, inbox, documents and the
// launcher are routes inside it (src/shell/router.ts), not entries of their
// own. The rule is that whatever answers `/` is index.html, so making the
// shell serve `/` decided its file name — and left nginx untouched, since its
// `index` directive and `try_files` fallback already point there.
const editorEntries = {
  index: resolve(pkgDir, 'index.html'),
  // The door. Its own entry precisely because it must boot when the shell
  // bundle cannot — see src/login/LoginApp.vue.
  login: resolve(pkgDir, 'login.html'),
  settings: resolve(pkgDir, 'settings.html'),
  insights: resolve(pkgDir, 'insights.html'),
  runs: resolve(pkgDir, 'runs.html'),
  users: resolve(pkgDir, 'users.html'),
  profile: resolve(pkgDir, 'profile.html'),
  'connected-accounts': resolve(pkgDir, 'connected-accounts.html'),
};

// No history-fallback plumbing for the shell's routes (`/cortex`, `/chat`, …),
// and that is a measured absence rather than an oversight. Production nginx
// already resolves them: its `index` directive and its `try_files` fallback
// both name index.html, which IS the shell. And Vite's dev server does the
// same for free — `appType` defaults to `'spa'`, which serves index.html for
// any extensionless path that accepts HTML. Verified by requesting `/cortex`
// from a dev server that had no such middleware and getting the shell entry.
//
// If `appType: 'mpa'` is ever set here, that changes and the routes need an
// explicit rewrite in the middleware below.

/**
 * Dev-server stand-in for the gateway's anti-framing headers on the login
 * page. Framed, a click on it could be stolen (clickjacking); production
 * sets the same headers in the face nginx. Only the dev server is affected.
 */
function vanceNoFramingDevHeaders(): Plugin {
  const pages = new Set(['/login', '/login.html']);
  return {
    name: 'vance-no-framing-dev-headers',
    apply: 'serve',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const pathname = (req.url ?? '').split('?')[0];
        if (pages.has(pathname)) {
          res.setHeader('Content-Security-Policy', "frame-ancestors 'none'");
          res.setHeader('X-Frame-Options', 'DENY');
        }
        next();
      });
    },
  };
}

export default defineConfig({
  plugins: [
    vue(),
    vanceNoFramingDevHeaders(),
  ],
  server: {
    // FACE_PORT / BRAIN_PORT override the defaults for local multi-pod
    // dev: `BRAIN_PORT=9991 FACE_PORT=9901 pnpm dev` pairs one face
    // dev-server with one brain instance. See package.json scripts
    // `dev:1` and `dev:2`.
    port: Number(process.env.FACE_PORT ?? 9900),
    proxy: {
      '/brain': {
        // Dev-server proxy target — only used by `pnpm dev`. Production
        // bundles never see this; the deployed face is same-origin-
        // served by the brain in docker / k8s, and the (forthcoming)
        // runtime config.json carries the public URL when the two
        // are split.
        target: `http://localhost:${process.env.BRAIN_PORT ?? 9990}`,
        changeOrigin: true,
        ws: true,
      },
    },
  },
  resolve: {
    alias: {
      '@': resolve(pkgDir, './src'),
      '@components': resolve(pkgDir, './src/components'),
      '@composables': resolve(pkgDir, './src/composables'),
    },
  },
  build: {
    // ES2022 unlocks top-level await — used by every editor's `main.ts` to
    // call `ensureAuthenticated()` before mounting. Browser baseline is fine
    // for our target audience (modern Chromium/Firefox/Safari from 2022+).
    target: 'es2022',
    outDir: 'dist',
    sourcemap: true,
    // Vite 8 defaults CSS minification to LightningCSS, which hard-errors on
    // the throwaway rules Tailwind's JIT emits when it mistakes a regex
    // character class (e.g. `/[-:.]/` in a component) for an arbitrary
    // property. esbuild — the pre-Vite-8 default — tolerates them, so keep it.
    cssMinify: 'esbuild',
    rollupOptions: {
      input: editorEntries,
    },
  },
});
