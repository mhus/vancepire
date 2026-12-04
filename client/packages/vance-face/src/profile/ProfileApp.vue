<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  applyTheme,
  getMe,
  type WebUiLevel,
  type WebUiTheme,
} from '@/platform';
import {
  isSpeechSynthesisSupported,
  listVoices,
  onVoicesChanged,
} from '@/platform/speechWeb';
import {
  defaultTalkCommands,
  parseTalkCommands,
  resolveSpeechLanguage,
  type TalkCommandAction,
  type TalkCommandConfig,
} from '@/platform/speechSettings';
import {
  DEFAULT_RATE,
  DEFAULT_VOLUME,
  MAX_RATE,
  MAX_VOLUME,
  MIN_RATE,
  MIN_VOLUME,
} from '@vance/shared';
import {
  EditorShell,
  type SideTab,
  VAlert,
  VButton,
  VCard,
  VCheckbox,
  VInput,
  VRange,
  VSelect,
  VSideTabs,
} from '@components/index';
import { useProfile } from '@composables/useProfile';

const { t } = useI18n();
const {
  profile, loading, error, load, saveIdentity, saveSetting, deleteSetting, changePassword,
} = useProfile();

/** Tenant role of the signed-in user, from the current `/me` answer. */
const tenantRole = computed(() => getMe()?.tenantRole ?? null);

// Left-rail tabs. Ids double as the URL hash fragment (deep-linkable:
// profile.html#speech) and the VSideTabs slot names.
const activeTab = ref('identity');

const tabs = computed<SideTab[]>(() => [
  { id: 'identity', label: t('profile.identity.title') },
  { id: 'security', label: t('profile.security.title') },
  { id: 'preferences', label: t('profile.preferences.title') },
  { id: 'speech', label: t('profile.speech.title') },
  { id: 'teams', label: t('profile.teams.title'), badge: profile.value?.teams.length },
]);

// ─── Password change (self-service) ───────────────────────────────
// Minimum length mirrors the server policy (PasswordPolicyService.MIN_LENGTH).
// The server is authoritative — this constant only drives the inline hint and
// a cheap pre-submit check; the real enforcement (length, byte cap, common
// list) happens server-side and its message is shown verbatim on rejection.
const PASSWORD_MIN_LENGTH = 10;
const currentPasswordDraft = ref('');
const newPasswordDraft = ref('');
const repeatPasswordDraft = ref('');
const passwordBusy = ref(false);
const passwordError = ref<string | null>(null);
const passwordSaved = ref<string | null>(null);

async function onChangePassword(): Promise<void> {
  passwordError.value = null;
  passwordSaved.value = null;
  const current = currentPasswordDraft.value;
  const next = newPasswordDraft.value;
  if (!current || !next) {
    passwordError.value = t('profile.security.required');
    return;
  }
  if (next !== repeatPasswordDraft.value) {
    passwordError.value = t('profile.security.mismatch');
    return;
  }
  if (next.length < PASSWORD_MIN_LENGTH) {
    passwordError.value = t('profile.security.tooShort', { min: PASSWORD_MIN_LENGTH });
    return;
  }
  passwordBusy.value = true;
  try {
    await changePassword(current, next);
    currentPasswordDraft.value = '';
    newPasswordDraft.value = '';
    repeatPasswordDraft.value = '';
    passwordSaved.value = t('profile.security.changed');
  } catch (e) {
    passwordError.value = e instanceof Error ? e.message : t('profile.security.failed');
  } finally {
    passwordBusy.value = false;
  }
}

const titleDraft = ref('');
const emailDraft = ref('');
const chatLanguageDraft = ref<string>('');
const themeDraft = ref<WebUiTheme>('auto');
const uiLevelDraft = ref<WebUiLevel>('standard');
const identitySaved = ref<string | null>(null);
const chatLanguageSaved = ref<string | null>(null);
const themeSaved = ref<string | null>(null);
const uiLevelSaved = ref<string | null>(null);
const openDocsNewTabDraft = ref<boolean>(true);
const openDocsNewTabSaved = ref<string | null>(null);
const timezoneDraft = ref<string>('');
const timezoneSaved = ref<string | null>(null);
// Guards the one-time "seed the browser timezone when unset" write so
// the watch (immediate + fires on every save) doesn't loop.
let timezoneAutoSeeded = false;

const CHAT_LANGUAGE_KEY = 'chat.language';
const THEME_KEY = 'webui.theme';
const UI_LEVEL_KEY = 'webui.uiLevel';
const OPEN_DOCS_NEW_TAB_KEY = 'webui.document.openInNewTab';
// display.timezone is not a webui.* key — it drives server-side prompt
// date injection, the current_time tool default, and scheduler
// timezone pinning (see TimezoneResolver). Cascade user → tenant → UTC.
const TIMEZONE_KEY = 'display.timezone';

// Small fallback for the rare browser without Intl.supportedValuesOf.
const FALLBACK_TIMEZONES = [
  'UTC', 'Europe/London', 'Europe/Berlin', 'Europe/Paris', 'Europe/Moscow',
  'America/New_York', 'America/Chicago', 'America/Denver', 'America/Los_Angeles',
  'America/Sao_Paulo', 'Asia/Kolkata', 'Asia/Dubai', 'Asia/Shanghai',
  'Asia/Tokyo', 'Asia/Singapore', 'Australia/Sydney', 'Pacific/Auckland',
];

function browserTimezone(): string {
  try {
    const tz = Intl.DateTimeFormat().resolvedOptions().timeZone;
    return tz && tz.length > 0 ? tz : 'UTC';
  } catch {
    return 'UTC';
  }
}
const SPEECH_VOICE_KEY = 'webui.speech.voiceUri';
const SPEECH_RATE_KEY = 'webui.speech.rate';
const SPEECH_VOLUME_KEY = 'webui.speech.volume';
const TALK_COMMANDS_KEY = 'webui.speech.talkCommands';

// Talk-mode spoken commands. The setting is one JSON blob; the form
// edits it as friendly fields (trigger names + a comma list per action)
// and rebuilds the JSON on save. "Reset" deletes the setting so the
// bundled default applies again. Order drives the template rows.
const TALK_ACTION_ORDER: readonly TalkCommandAction[] = [
  'send', 'clear', 'pause', 'resume', 'end',
];
const talkTriggerNamesDraft = ref<string>('');
const talkRequireNameDraft = ref<boolean>(true);
const talkAutoPauseDraft = ref<boolean>(false);
const talkWordsDraft = ref<Record<TalkCommandAction, string>>({
  send: '', clear: '', pause: '', resume: '', end: '',
});
const talkCommandsSaved = ref<string | null>(null);

function splitWords(csv: string): string[] {
  return csv.split(',').map((w) => w.trim()).filter(Boolean);
}

/** Populate the talk-command drafts from a config object. */
function fillTalkDrafts(cfg: TalkCommandConfig): void {
  talkTriggerNamesDraft.value = cfg.triggerNames.join(', ');
  talkRequireNameDraft.value = cfg.requireTriggerName;
  talkAutoPauseDraft.value = cfg.autoPause;
  for (const action of TALK_ACTION_ORDER) {
    talkWordsDraft.value[action] = (cfg.commands[action] ?? []).join(', ');
  }
}

/** Build a config object from the current drafts. */
function buildTalkConfig(): TalkCommandConfig {
  const fallback = defaultTalkCommands();
  const triggerNames = splitWords(talkTriggerNamesDraft.value);
  const commands = {} as TalkCommandConfig['commands'];
  for (const action of TALK_ACTION_ORDER) {
    const words = splitWords(talkWordsDraft.value[action]);
    commands[action] = words.length > 0 ? words : fallback.commands[action];
  }
  return {
    triggerNames: triggerNames.length > 0 ? triggerNames : fallback.triggerNames,
    requireTriggerName: talkRequireNameDraft.value,
    autoPause: talkAutoPauseDraft.value,
    commands,
  };
}

// Speech settings — voice depends on browser-provided voices for the
// resolved chat-language, rate + volume are numeric strings (server
// stores them prefixed with webui.speech.). Bridges the same chat.language
// cascade that the ChatComposer uses for speech recognition.
const speechSupported = ref(false);
const speechVoiceDraft = ref<string>('');
const speechRateDraft = ref<number>(DEFAULT_RATE);
const speechVolumeDraft = ref<number>(DEFAULT_VOLUME);
const speechVoiceSaved = ref<string | null>(null);
const speechRateSaved = ref<string | null>(null);
const speechVolumeSaved = ref<string | null>(null);

interface VoiceOption {
  value: string;
  label: string;
}
const voiceOptions = ref<VoiceOption[]>([]);
let voicesUnsubscribe: (() => void) | null = null;

function refreshVoiceOptions(): void {
  if (!speechSupported.value) return;
  const targetLang = resolveSpeechLanguage().toLowerCase().split('-')[0];
  const matching = listVoices()
    .filter((v) => v.lang.toLowerCase().replace('_', '-').split('-')[0] === targetLang)
    .slice()
    .sort((a, b) => a.name.localeCompare(b.name));
  voiceOptions.value = [
    { value: '', label: t('profile.speech.voiceAuto') },
    ...matching.map((v) => ({
      value: v.voiceURI,
      label: `${v.name} (${v.lang})${v.default ? t('profile.speech.voiceDefaultSuffix') : ''}`,
    })),
  ];
}

function asTheme(value: string | undefined | null): WebUiTheme {
  // Accept anything stored on the server but normalise unknown
  // values back to "auto" rather than rendering an empty selector.
  return value === 'light' || value === 'dark' ? value : 'auto';
}

function asUiLevel(value: string | undefined | null): WebUiLevel {
  return value === 'expert' || value === 'admin' ? 'expert' : 'standard';
}

// Chat language ("not set" → no user-level value → cascade falls
// through to the tenant or to LanguageResolver.DEFAULT_LANGUAGE).
// The UI itself is English; this is the language the agents answer in.
const chatLanguageOptions = computed(() => [
  { value: '', label: t('profile.preferences.chatLanguageNotSet') },
  { value: 'de', label: 'Deutsch' },
  { value: 'en', label: 'English' },
  { value: 'fr', label: 'Français' },
  { value: 'es', label: 'Español' },
  { value: 'it', label: 'Italiano' },
  { value: 'pl', label: 'Polski' },
]);

const themeOptions = computed(() => [
  { value: 'auto', label: t('profile.preferences.themeAuto') },
  { value: 'light', label: t('profile.preferences.themeLight') },
  { value: 'dark', label: t('profile.preferences.themeDark') },
]);

const uiLevelOptions = computed(() => [
  { value: 'standard', label: t('profile.preferences.uiLevelStandard') },
  { value: 'expert', label: t('profile.preferences.uiLevelExpert') },
]);

// Full IANA zone list from the browser when available; keeps the
// current value selectable even if the runtime doesn't enumerate it.
const timezoneOptions = computed(() => {
  const intlWithSupported = Intl as typeof Intl & {
    supportedValuesOf?: (key: string) => string[];
  };
  let zones: string[];
  try {
    zones = intlWithSupported.supportedValuesOf?.('timeZone') ?? [];
  } catch {
    zones = [];
  }
  if (zones.length === 0) zones = [...FALLBACK_TIMEZONES];
  if (timezoneDraft.value && !zones.includes(timezoneDraft.value)) {
    zones = [timezoneDraft.value, ...zones];
  }
  return zones.map((z) => ({ value: z, label: z }));
});

onMounted(() => {
  if (isSpeechSynthesisSupported()) {
    speechSupported.value = true;
    voicesUnsubscribe = onVoicesChanged(refreshVoiceOptions);
    refreshVoiceOptions();
  }
  void load();
});

onBeforeUnmount(() => {
  if (voicesUnsubscribe) voicesUnsubscribe();
});

// Sync the form drafts whenever the underlying profile object changes —
// happens on initial load and after every successful save (the
// composable replaces the ref with the server response).
watch(profile, (current) => {
  if (!current) return;
  titleDraft.value = current.title ?? '';
  emailDraft.value = current.email ?? '';
  chatLanguageDraft.value = current.webUiSettings?.[CHAT_LANGUAGE_KEY] ?? '';
  themeDraft.value = asTheme(current.webUiSettings?.[THEME_KEY]);
  uiLevelDraft.value = asUiLevel(current.webUiSettings?.[UI_LEVEL_KEY]);
  // Default true — only an explicit "false" turns it off; absent / any
  // other value (legacy / typo) stays on the new-tab default.
  openDocsNewTabDraft.value = current.webUiSettings?.[OPEN_DOCS_NEW_TAB_KEY] !== 'false';
  speechVoiceDraft.value = current.webUiSettings?.[SPEECH_VOICE_KEY] ?? '';
  speechRateDraft.value = parseSpeechRate(current.webUiSettings?.[SPEECH_RATE_KEY]);
  speechVolumeDraft.value = parseSpeechVolume(current.webUiSettings?.[SPEECH_VOLUME_KEY]);
  fillTalkDrafts(parseTalkCommands(current.webUiSettings?.[TALK_COMMANDS_KEY]));
  const storedTimezone = current.webUiSettings?.[TIMEZONE_KEY] ?? '';
  if (storedTimezone) {
    timezoneDraft.value = storedTimezone;
  } else if (!timezoneAutoSeeded) {
    // First visit with nothing configured: persist the browser's zone so
    // the server (prompt date block, current_time, scheduler) resolves a
    // real timezone even for headless turns — not just server UTC.
    timezoneAutoSeeded = true;
    const detected = browserTimezone();
    timezoneDraft.value = detected;
    void saveSetting(TIMEZONE_KEY, detected).catch(() => undefined);
  }
  // chat.language may have changed too — re-filter voice options.
  refreshVoiceOptions();
}, { immediate: true });

function parseSpeechRate(raw: string | undefined): number {
  if (!raw) return DEFAULT_RATE;
  const parsed = parseFloat(raw);
  if (!Number.isFinite(parsed)) return DEFAULT_RATE;
  return Math.max(MIN_RATE, Math.min(MAX_RATE, parsed));
}

function parseSpeechVolume(raw: string | undefined): number {
  if (!raw) return DEFAULT_VOLUME;
  const parsed = parseFloat(raw);
  if (!Number.isFinite(parsed)) return DEFAULT_VOLUME;
  return Math.max(MIN_VOLUME, Math.min(MAX_VOLUME, parsed));
}

async function onSaveIdentity(): Promise<void> {
  identitySaved.value = null;
  await saveIdentity({
    title: titleDraft.value.trim(),
    email: emailDraft.value.trim(),
  }).catch(() => undefined);
  if (!error.value) {
    identitySaved.value = t('profile.identity.saved');
  }
}

async function onChatLanguageChanged(value: string | null): Promise<void> {
  chatLanguageSaved.value = null;
  const next = value ?? '';
  chatLanguageDraft.value = next;
  // "Not set" → DELETE the user-scope setting so the cascade falls
  // through to the tenant default (or LanguageResolver.DEFAULT_LANGUAGE).
  // Any concrete code is a PUT — same path as the other prefs.
  if (next === '') {
    await deleteSetting(CHAT_LANGUAGE_KEY).catch(() => undefined);
  } else {
    await saveSetting(CHAT_LANGUAGE_KEY, next).catch(() => undefined);
  }
  if (!error.value) {
    chatLanguageSaved.value = t('profile.preferences.chatLanguageSaved');
  }
}

async function onThemeChanged(value: string | null): Promise<void> {
  themeSaved.value = null;
  const next = asTheme(value);
  themeDraft.value = next;
  // "auto" is encoded server-side as the absence of the setting —
  // pass null so the brain DELETEs it. light / dark are stored as-is.
  await saveSetting(THEME_KEY, next === 'auto' ? null : next).catch(() => undefined);
  if (!error.value) {
    // saveSetting reloaded `/me`; flip the DOM theme here so the change
    // is visible without waiting for a page reload.
    applyTheme(next);
    themeSaved.value = t('profile.preferences.themeSaved');
  }
}

async function onUiLevelChanged(value: string | null): Promise<void> {
  uiLevelSaved.value = null;
  const next = asUiLevel(value);
  uiLevelDraft.value = next;
  // "standard" is the default and stored as the absence of the
  // setting — same convention as theme=auto / language="".
  await saveSetting(UI_LEVEL_KEY, next === 'standard' ? null : next).catch(() => undefined);
  if (!error.value) {
    // Index-page tile filtering reads {@link getActiveUiLevel} from
    // `/me`, which saveSetting just reloaded.
    uiLevelSaved.value = t('profile.preferences.uiLevelSaved');
  }
}

async function onTimezoneChanged(value: string | null): Promise<void> {
  timezoneSaved.value = null;
  const next = value ?? '';
  if (!next) return;
  timezoneDraft.value = next;
  // Always concrete — a blank timezone would drop headless turns back to
  // server UTC, so there is no "unset" option here.
  await saveSetting(TIMEZONE_KEY, next).catch(() => undefined);
  if (!error.value) {
    timezoneSaved.value = t('profile.preferences.timezoneSaved');
  }
}

async function onOpenDocsNewTabChanged(value: boolean): Promise<void> {
  openDocsNewTabSaved.value = null;
  openDocsNewTabDraft.value = value;
  // True is the default — store it as the absence of the setting so
  // the cookie/DB stay tidy. Only the explicit opt-out is persisted.
  if (value) {
    await deleteSetting(OPEN_DOCS_NEW_TAB_KEY).catch(() => undefined);
  } else {
    await saveSetting(OPEN_DOCS_NEW_TAB_KEY, 'false').catch(() => undefined);
  }
  if (!error.value) {
    openDocsNewTabSaved.value = t('profile.preferences.openDocsNewTabSaved');
  }
}

async function onSpeechVoiceChanged(value: string | null): Promise<void> {
  speechVoiceSaved.value = null;
  const next = value ?? '';
  speechVoiceDraft.value = next;
  // Empty value clears the override → resolveVoice() falls back to
  // the first voice in the resolved language.
  if (next === '') {
    await deleteSetting(SPEECH_VOICE_KEY).catch(() => undefined);
  } else {
    await saveSetting(SPEECH_VOICE_KEY, next).catch(() => undefined);
  }
  if (!error.value) {
    speechVoiceSaved.value = t('profile.speech.voiceSaved');
  }
}

async function onSpeechRateInput(value: number): Promise<void> {
  speechRateSaved.value = null;
  if (!Number.isFinite(value)) return;
  const clamped = Math.max(MIN_RATE, Math.min(MAX_RATE, value));
  speechRateDraft.value = clamped;
  if (clamped === DEFAULT_RATE) {
    await deleteSetting(SPEECH_RATE_KEY).catch(() => undefined);
  } else {
    await saveSetting(SPEECH_RATE_KEY, String(clamped)).catch(() => undefined);
  }
  if (!error.value) {
    speechRateSaved.value = t('profile.speech.rateSaved');
  }
}

async function onSpeechVolumeInput(value: number): Promise<void> {
  speechVolumeSaved.value = null;
  if (!Number.isFinite(value)) return;
  const clamped = Math.max(MIN_VOLUME, Math.min(MAX_VOLUME, value));
  speechVolumeDraft.value = clamped;
  if (clamped === DEFAULT_VOLUME) {
    await deleteSetting(SPEECH_VOLUME_KEY).catch(() => undefined);
  } else {
    await saveSetting(SPEECH_VOLUME_KEY, String(clamped)).catch(() => undefined);
  }
  if (!error.value) {
    speechVolumeSaved.value = t('profile.speech.volumeSaved');
  }
}

async function onSaveTalkCommands(): Promise<void> {
  talkCommandsSaved.value = null;
  const built = buildTalkConfig();
  // Byte-identical to the bundled default → store nothing so the cookie
  // / DB stay tidy and future default changes are picked up.
  const isDefault = JSON.stringify(built) === JSON.stringify(defaultTalkCommands());
  if (isDefault) {
    await deleteSetting(TALK_COMMANDS_KEY).catch(() => undefined);
  } else {
    await saveSetting(TALK_COMMANDS_KEY, JSON.stringify(built)).catch(() => undefined);
  }
  if (!error.value) {
    talkCommandsSaved.value = t('profile.speech.talkCommandsSaved');
  }
}

async function onResetTalkCommands(): Promise<void> {
  talkCommandsSaved.value = null;
  fillTalkDrafts(defaultTalkCommands());
  await deleteSetting(TALK_COMMANDS_KEY).catch(() => undefined);
  if (!error.value) {
    talkCommandsSaved.value = t('profile.speech.talkCommandsReset');
  }
}
</script>

<template>
  <EditorShell :title="$t('profile.pageTitle')">
    <div class="container mx-auto px-4 py-8 max-w-5xl flex flex-col gap-6">
      <VAlert v-if="error" variant="error">{{ error }}</VAlert>

      <div v-if="loading && !profile" class="text-sm text-(--v-label-secondary)">
        {{ $t('profile.loading') }}
      </div>

      <template v-else-if="profile">
        <VSideTabs v-model="activeTab" :tabs="tabs" sync-hash>
        <template #identity>
        <!-- Identity ─────────────────────────────────────────────────────── -->
        <VCard :title="$t('profile.identity.title')">
          <div class="flex flex-col gap-3">
            <div class="text-sm text-(--v-label-secondary)">
              <span class="font-mono">{{ profile.tenantId }}</span>
              <span class="mx-1">·</span>
              <span class="font-mono">{{ profile.name }}</span>
            </div>
            <VInput
              v-model="titleDraft"
              :label="$t('profile.identity.displayName')"
              :disabled="loading"
              :placeholder="$t('profile.identity.displayNamePlaceholder')"
            />
            <VInput
              v-model="emailDraft"
              :label="$t('profile.identity.email')"
              type="email"
              :disabled="loading"
              autocomplete="email"
            />
            <div class="flex items-center gap-3">
              <VButton
                variant="primary"
                :loading="loading"
                @click="onSaveIdentity"
              >
                {{ $t('common.save') }}
              </VButton>
              <span v-if="identitySaved" class="text-(--v-success) text-sm">
                {{ identitySaved }}
              </span>
            </div>
            <div
              v-if="profile.brainVersion || tenantRole"
              class="text-xs text-(--v-label-tertiary) pt-2 mt-1 border-t border-(--v-separator)"
            >
              <template v-if="tenantRole">
                {{ $t('profile.identity.role') }}:
                <span class="font-mono">{{ $t('users.role.options.' + tenantRole) }}</span>
                <span class="mx-1">·</span>
              </template>
              {{ $t('profile.identity.serverVersion') }}:
              <span class="font-mono">{{ profile.brainVersion }}</span>
              <span v-if="profile.brainBuildTime"> · {{ profile.brainBuildTime }}</span>
            </div>
          </div>
        </VCard>
        </template>

        <template #security>
        <!-- Security ─────────────────────────────────────────────────────── -->
        <VCard :title="$t('profile.security.title')">
          <p class="text-sm text-(--v-label-secondary) mb-3">
            {{ $t('profile.security.description') }}
          </p>
          <div class="flex flex-col gap-3 max-w-md">
            <VInput
              v-model="currentPasswordDraft"
              :label="$t('profile.security.currentPassword')"
              type="password"
              autocomplete="current-password"
              :disabled="passwordBusy"
            />
            <VInput
              v-model="newPasswordDraft"
              :label="$t('profile.security.newPassword')"
              :help="$t('profile.security.newPasswordHelp', { min: PASSWORD_MIN_LENGTH })"
              type="password"
              autocomplete="new-password"
              :disabled="passwordBusy"
            />
            <VInput
              v-model="repeatPasswordDraft"
              :label="$t('profile.security.repeatPassword')"
              type="password"
              autocomplete="new-password"
              :disabled="passwordBusy"
            />
            <VAlert v-if="passwordError" variant="error">{{ passwordError }}</VAlert>
            <div class="flex items-center gap-3">
              <VButton
                variant="primary"
                :loading="passwordBusy"
                @click="onChangePassword"
              >
                {{ $t('profile.security.submit') }}
              </VButton>
              <span v-if="passwordSaved" class="text-(--v-success) text-sm">
                {{ passwordSaved }}
              </span>
            </div>
          </div>
        </VCard>
        </template>

        <template #preferences>
        <!-- Preferences ──────────────────────────────────────────────────── -->
        <VCard :title="$t('profile.preferences.title')">
          <p class="text-sm text-(--v-label-secondary) mb-3">
            {{ $t('profile.preferences.description') }}
          </p>
          <div class="flex flex-col gap-3">
            <VSelect
              :model-value="chatLanguageDraft"
              :options="chatLanguageOptions"
              :label="$t('profile.preferences.chatLanguage')"
              :disabled="loading"
              @update:model-value="onChatLanguageChanged"
            />
            <p class="text-xs text-(--v-label-secondary) -mt-2">
              {{ $t('profile.preferences.chatLanguageDescription') }}
            </p>
            <span v-if="chatLanguageSaved" class="text-(--v-success) text-sm">
              {{ chatLanguageSaved }}
            </span>
            <VSelect
              :model-value="timezoneDraft"
              :options="timezoneOptions"
              :label="$t('profile.preferences.timezone')"
              :disabled="loading"
              @update:model-value="onTimezoneChanged"
            />
            <p class="text-xs text-(--v-label-secondary) -mt-2">
              {{ $t('profile.preferences.timezoneDescription') }}
            </p>
            <span v-if="timezoneSaved" class="text-(--v-success) text-sm">
              {{ timezoneSaved }}
            </span>
            <VSelect
              :model-value="themeDraft"
              :options="themeOptions"
              :label="$t('profile.preferences.theme')"
              :disabled="loading"
              @update:model-value="onThemeChanged"
            />
            <span v-if="themeSaved" class="text-(--v-success) text-sm">
              {{ themeSaved }}
            </span>
            <VSelect
              :model-value="uiLevelDraft"
              :options="uiLevelOptions"
              :label="$t('profile.preferences.uiLevel')"
              :disabled="loading"
              @update:model-value="onUiLevelChanged"
            />
            <p class="text-xs text-(--v-label-secondary) -mt-2">
              {{ $t('profile.preferences.uiLevelDescription') }}
            </p>
            <span v-if="uiLevelSaved" class="text-(--v-success) text-sm">
              {{ uiLevelSaved }}
            </span>
            <VCheckbox
              :model-value="openDocsNewTabDraft"
              :label="$t('profile.preferences.openDocsNewTab')"
              :help="$t('profile.preferences.openDocsNewTabDescription')"
              :disabled="loading"
              @update:model-value="onOpenDocsNewTabChanged"
            />
            <span v-if="openDocsNewTabSaved" class="text-(--v-success) text-sm">
              {{ openDocsNewTabSaved }}
            </span>
          </div>
        </VCard>
        </template>

        <template #speech>
        <!-- Speech & Audio ───────────────────────────────────────────────── -->
        <VCard :title="$t('profile.speech.title')">
          <p class="text-sm text-(--v-label-secondary) mb-3">
            {{ $t('profile.speech.description') }}
          </p>
          <div class="flex flex-col gap-3">
            <template v-if="speechSupported">
              <VSelect
                :model-value="speechVoiceDraft"
                :options="voiceOptions"
                :label="$t('profile.speech.voice')"
                :disabled="loading"
                @update:model-value="onSpeechVoiceChanged"
              />
              <span v-if="speechVoiceSaved" class="text-(--v-success) text-sm">
                {{ speechVoiceSaved }}
              </span>
              <div>
                <div class="text-sm font-medium mb-1 flex justify-between">
                  <span>{{ $t('profile.speech.rate') }}</span>
                  <span class="text-(--v-label-secondary)">{{ speechRateDraft.toFixed(2) }}×</span>
                </div>
                <VRange
                  class="w-full"
                  size="sm"
                  :model-value="speechRateDraft"
                  :min="MIN_RATE"
                  :max="MAX_RATE"
                  :step="0.05"
                  :disabled="loading"
                  @input="speechRateDraft = $event"
                  @change="onSpeechRateInput"
                />
                <span v-if="speechRateSaved" class="text-(--v-success) text-sm">
                  {{ speechRateSaved }}
                </span>
              </div>
              <div>
                <div class="text-sm font-medium mb-1 flex justify-between">
                  <span>{{ $t('profile.speech.volume') }}</span>
                  <span class="text-(--v-label-secondary)">{{ Math.round(speechVolumeDraft * 100) }}%</span>
                </div>
                <VRange
                  class="w-full"
                  size="sm"
                  :model-value="speechVolumeDraft"
                  :min="MIN_VOLUME"
                  :max="MAX_VOLUME"
                  :step="0.05"
                  :disabled="loading"
                  @input="speechVolumeDraft = $event"
                  @change="onSpeechVolumeInput"
                />
                <span v-if="speechVolumeSaved" class="text-(--v-success) text-sm">
                  {{ speechVolumeSaved }}
                </span>
              </div>
            </template>
            <p v-else class="text-sm text-(--v-label-secondary)">
              {{ $t('profile.speech.voiceUnsupported') }}
            </p>

            <!-- Talk-mode spoken commands ─────────────────────────────── -->
            <div class="border-t border-(--v-separator) pt-4 mt-2 flex flex-col gap-3">
              <div>
                <h3 class="text-sm font-semibold">
                  {{ $t('profile.speech.talkCommandsTitle') }}
                </h3>
                <p class="text-xs text-(--v-label-secondary) mt-1">
                  {{ $t('profile.speech.talkCommandsDescription') }}
                </p>
              </div>
              <VInput
                v-model="talkTriggerNamesDraft"
                :label="$t('profile.speech.talkTriggerNames')"
                :help="$t('profile.speech.talkTriggerNamesHelp')"
                :disabled="loading"
                :placeholder="$t('profile.speech.talkTriggerNamesPlaceholder')"
              />
              <VCheckbox
                v-model="talkRequireNameDraft"
                :label="$t('profile.speech.talkRequireName')"
                :help="$t('profile.speech.talkRequireNameHelp')"
                :disabled="loading"
              />
              <VCheckbox
                v-model="talkAutoPauseDraft"
                :label="$t('profile.speech.talkAutoPause')"
                :help="$t('profile.speech.talkAutoPauseHelp')"
                :disabled="loading"
              />
              <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <VInput
                  v-for="action in TALK_ACTION_ORDER"
                  :key="action"
                  v-model="talkWordsDraft[action]"
                  :label="$t(`profile.speech.talkAction.${action}`)"
                  :disabled="loading"
                />
              </div>
              <div class="flex items-center gap-3">
                <VButton variant="primary" :loading="loading" @click="onSaveTalkCommands">
                  {{ $t('profile.speech.talkCommandsSave') }}
                </VButton>
                <VButton variant="plain" :disabled="loading" @click="onResetTalkCommands">
                  {{ $t('profile.speech.talkCommandsResetBtn') }}
                </VButton>
                <span v-if="talkCommandsSaved" class="text-(--v-success) text-sm">
                  {{ talkCommandsSaved }}
                </span>
              </div>
            </div>
          </div>
        </VCard>
        </template>


        <template #teams>
        <!-- Teams ────────────────────────────────────────────────────────── -->
        <VCard :title="$t('profile.teams.title')">
          <p v-if="profile.teams.length === 0" class="text-sm text-(--v-label-secondary)">
            {{ $t('profile.teams.empty') }}
          </p>
          <ul v-else class="flex flex-col gap-2">
            <li
              v-for="team in profile.teams"
              :key="team.id || team.name"
              class="flex items-center justify-between"
            >
              <div>
                <div class="font-semibold">
                  {{ team.title || team.name }}
                </div>
                <div class="text-xs text-(--v-label-secondary) font-mono">{{ team.name }}</div>
              </div>
              <div class="flex items-center gap-2">
                <span class="text-xs text-(--v-label-secondary)">
                  {{
                    team.members.length === 1
                      ? $t('profile.teams.memberCountOne', { count: team.members.length })
                      : $t('profile.teams.memberCountOther', { count: team.members.length })
                  }}
                </span>
                <span
                  v-if="!team.enabled"
                  class="text-xs text-(--v-warning)"
                  :title="$t('profile.teams.disabledTooltip')"
                >{{ $t('profile.teams.disabled') }}</span>
              </div>
            </li>
          </ul>
        </VCard>
        </template>
        </VSideTabs>

      </template>
    </div>
  </EditorShell>
</template>
