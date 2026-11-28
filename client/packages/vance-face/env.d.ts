/// <reference types="vite/client" />

declare module '*.vue' {
  import type { DefineComponent } from 'vue';
  const component: DefineComponent<Record<string, unknown>, Record<string, unknown>, unknown>;
  export default component;
}

interface ImportMetaEnv {
  // Note: no VITE_BRAIN_URL here — runtime config lives in
  // `/config.json` (see vance-face/public/config.json + the docker
  // entrypoint that overwrites it at pod start). Build-time env vars
  // would re-bake the URL into every bundle and prevent image reuse
  // across deployments.
  readonly VITE_VANCE_COLOR_WORKER?: string;
  readonly VITE_VANCE_COLOR_USER_FG?: string;
  readonly VITE_VANCE_COLOR_USER_BG?: string;
  readonly VITE_VANCE_COLOR_ASSISTANT_FG?: string;
  readonly VITE_VANCE_COLOR_ASSISTANT_BG?: string;
  readonly VITE_VANCE_COLOR_SYSTEM_FG?: string;
  readonly VITE_VANCE_COLOR_SYSTEM_BG?: string;
  readonly VITE_VANCE_LINE_MAX_CHARS?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
