<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  EditorShell,
  type FocusZone,
  MarkdownView,
  VAlert,
  VButton,
  VCard,
  VCheckbox,
  VEmptyState,
  VIconButton,
  VInput,
  VModal,
  VSelect,
  VTextarea,
  useConfirm,
} from '@/components';
import { useAdminUsers } from '@/composables/useAdminUsers';
import { useAdminTeams } from '@/composables/useAdminTeams';
import { useScopeSettings } from '@/composables/useScopeSettings';
import { useHelp } from '@/composables/useHelp';
import { TENANT_ROLES, tenantRoleAtLeast, useTenantRoles } from '@/composables/useRoles';
import { useMe } from '@/composables/useMe';
import { getUsername, isEncryptedSettingType } from '@vance/shared';
import {
  SettingType,
  TenantRole,
  type SettingDto,
  type TeamDto,
  type UserDto,
} from '@vance/generated';

const { t } = useI18n();
const confirmAction = useConfirm();
const usersState = useAdminUsers();
const teamsState = useAdminTeams();
const settingsState = useScopeSettings();
const help = useHelp();
const rolesState = useTenantRoles();
const currentUsername = getUsername() ?? '';

// The caller's own tenant role: nobody assigns above it, and nobody changes
// the role of someone above it — the server refuses both, the select only
// offers what can succeed.
const meState = useMe();
const myTenantRole = computed<TenantRole | null>(() => meState.me.value?.tenantRole ?? null);
const roleDraft = ref<TenantRole>(TenantRole.USER);
const assignableRoles = computed(() =>
  TENANT_ROLES.filter((r) => tenantRoleAtLeast(myTenantRole.value, r)).map((value) => ({
    value,
    label: t(`users.role.options.${value}`),
  })));
const selectedUserRole = computed<TenantRole>(() =>
  selectedUser.value ? rolesState.roleOf(selectedUser.value.name) : TenantRole.USER);
const canChangeSelectedRole = computed(() =>
  tenantRoleAtLeast(myTenantRole.value, TenantRole.ADMIN)
  && tenantRoleAtLeast(myTenantRole.value, selectedUserRole.value)
  && !(selectedUser.value?.name.startsWith('_') ?? false));

// SettingType labels are the wire-enum values themselves — they're
// recognisable across UI languages, no translation needed.
const settingTypeOptions = [
  { value: SettingType.STRING, label: 'STRING' },
  { value: SettingType.INT, label: 'INT' },
  { value: SettingType.LONG, label: 'LONG' },
  { value: SettingType.DOUBLE, label: 'DOUBLE' },
  { value: SettingType.BOOLEAN, label: 'BOOLEAN' },
  // The two encrypted types differ only in who may read them, and neither name
  // says that, so the qualifier is part of the label. PASSWORD is usable by
  // connectors (SMTP/IMAP, REST/MCP packs) — it is only agents and scripts that
  // cannot see it. The realistic mis-pick is HIDDEN, taken for the harmless
  // choice, which weakens a connector credential for nothing.
  { value: SettingType.PASSWORD, label: 'PASSWORD (server & connectors only)' },
  { value: SettingType.HIDDEN, label: 'HIDDEN (agents/scripts too)' },
];
const editingKey = ref<string | null>(null);
const editValue = ref('');
const editDescription = ref('');
const newSettingKey = ref('');
const newSettingValue = ref('');
const newSettingType = ref<SettingType>(SettingType.STRING);
const newSettingDescription = ref('');

type Selection =
  | { kind: 'user'; name: string }
  | { kind: 'team'; name: string };

const selection = ref<Selection | null>(null);
const banner = ref<string | null>(null);
const formError = ref<string | null>(null);
const showInternalUsers = ref(false);

const visibleUsers = computed<UserDto[]>(() =>
  showInternalUsers.value
    ? usersState.users.value
    : usersState.users.value.filter(u => !u.name.startsWith('_')));

// Sidebar (users + teams tree) vs. main (detail form) vs. right
// (help). Same focus convention as DocumentApp / ScopesApp etc.
const focusZone = ref<FocusZone>('main');

// ─── User form state ────────────────────────────────────────────────────
const userForm = reactive({
  title: '',
  email: '',
  status: 'ACTIVE',
});
const userStatusOptions = [
  { value: 'ACTIVE', label: 'ACTIVE' },
  { value: 'DISABLED', label: 'DISABLED' },
  { value: 'PENDING', label: 'PENDING' },
];

// ─── Team form state ────────────────────────────────────────────────────
const teamForm = reactive({
  title: '',
  enabled: true,
  membersText: '',
});

// ─── Modals ─────────────────────────────────────────────────────────────
const showCreateUser = ref(false);
const newUserName = ref('');
const newUserTitle = ref('');
const newUserEmail = ref('');
const newUserPassword = ref('');
const newUserError = ref<string | null>(null);
const showCreateTeam = ref(false);
const newTeamName = ref('');
const newTeamTitle = ref('');
const newTeamMembersText = ref('');
const newTeamError = ref<string | null>(null);

const showSetPassword = ref(false);
const passwordPlaintext = ref('');
const passwordPlaintextRepeat = ref('');
const passwordError = ref<string | null>(null);

const NAME_PATTERN_USER = /^[a-z0-9][a-z0-9_.-]*$/;
const NAME_PATTERN_TEAM = /^[a-z0-9][a-z0-9_-]*$/;

// ─── Derived ────────────────────────────────────────────────────────────

const selectedUser = computed<UserDto | null>(() => {
  const sel = selection.value;
  if (sel?.kind !== 'user') return null;
  return usersState.users.value.find(u => u.name === sel.name) ?? null;
});

const selectedTeam = computed<TeamDto | null>(() => {
  const sel = selection.value;
  if (sel?.kind !== 'team') return null;
  return teamsState.teams.value.find(t => t.name === sel.name) ?? null;
});

const isOwnAccount = computed(() =>
  selectedUser.value?.name === currentUsername);

const breadcrumbs = computed<string[]>(() => {
  const sel = selection.value;
  if (!sel) return [];
  return [
    sel.kind === 'user'
      ? t('users.breadcrumbs.userPrefix', { name: sel.name })
      : t('users.breadcrumbs.teamPrefix', { name: sel.name }),
  ];
});

const combinedError = computed<string | null>(() =>
  usersState.error.value || teamsState.error.value || settingsState.error.value || rolesState.error.value);

// ─── Lifecycle ──────────────────────────────────────────────────────────

onMounted(async () => {
  await Promise.all([
    usersState.reload(),
    teamsState.reload(),
    rolesState.reload(),
    meState.load(),
    help.load('user-team-admin.md'),
  ]);
});

watch(selection, async (sel) => {
  banner.value = null;
  formError.value = null;
  resetSettingEditor();
  populateForm();
  if (sel?.kind === 'user') {
    await settingsState.load('user', sel.name);
  } else {
    settingsState.clear();
  }
});

function resetSettingEditor(): void {
  editingKey.value = null;
  editValue.value = '';
  editDescription.value = '';
  newSettingKey.value = '';
  newSettingValue.value = '';
  newSettingType.value = SettingType.STRING;
  newSettingDescription.value = '';
}

async function addUserSetting(): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  const key = newSettingKey.value.trim();
  if (!key) return;
  try {
    await settingsState.upsert(
      'user',
      selection.value.name,
      key,
      // Only an empty PASSWORD means "no value": it creates the row without
      // storing a secret. For every other type an empty value is a deliberate
      // "explicitly empty here" — it must persist as "" so the cascade stops
      // at this scope instead of falling through to the outer layer. Sending
      // null would store null, which keeps cascading.
      isEncryptedSettingType(newSettingType.value) && newSettingValue.value === ''
        ? null
        : newSettingValue.value,
      newSettingType.value,
      newSettingDescription.value.trim() || null,
    );
    resetSettingEditor();
  } catch {
    /* error in settingsState.error */
  }
}

function startEditUserSetting(s: SettingDto): void {
  editingKey.value = s.key;
  editValue.value = isEncryptedSettingType(s.type) ? '' : (s.value ?? '');
  editDescription.value = s.description ?? '';
}

function cancelEditUserSetting(): void {
  editingKey.value = null;
}

async function saveEditUserSetting(s: SettingDto): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  try {
    await settingsState.upsert(
      'user',
      selection.value.name,
      s.key,
      editValue.value === '' && isEncryptedSettingType(s.type) ? null : editValue.value,
      s.type,
      editDescription.value || null,
    );
    editingKey.value = null;
  } catch {
    /* error */
  }
}

async function deleteUserSetting(s: SettingDto): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  if (!await confirmAction({
    message: t('users.user.settings.confirmDelete', { key: s.key }),
    confirmLabel: t('common.delete'),
  })) return;
  try {
    await settingsState.remove('user', selection.value.name, s.key);
  } catch {
    /* error */
  }
}

watch(() => selectedUser.value, () => {
  if (selection.value?.kind === 'user') populateForm();
});
watch(() => selectedTeam.value, () => {
  if (selection.value?.kind === 'team') populateForm();
});

watch(selectedUserRole, (role) => {
  roleDraft.value = role;
});

function populateForm(): void {
  if (selectedUser.value) {
    roleDraft.value = selectedUserRole.value;
    userForm.title = selectedUser.value.title ?? '';
    userForm.email = selectedUser.value.email ?? '';
    userForm.status = selectedUser.value.status;
  } else if (selectedTeam.value) {
    teamForm.title = selectedTeam.value.title ?? '';
    teamForm.enabled = selectedTeam.value.enabled;
    teamForm.membersText = selectedTeam.value.members.join('\n');
  }
}

// ─── Selection ──────────────────────────────────────────────────────────

function selectUser(name: string): void {
  selection.value = { kind: 'user', name };
}
function selectTeam(name: string): void {
  selection.value = { kind: 'team', name };
}

function isSelectedUser(u: UserDto): boolean {
  return selection.value?.kind === 'user' && selection.value.name === u.name;
}
function isSelectedTeam(t: TeamDto): boolean {
  return selection.value?.kind === 'team' && selection.value.name === t.name;
}

// ─── Save / Delete ──────────────────────────────────────────────────────

async function saveUser(): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  formError.value = null;
  banner.value = null;
  if (userForm.status === 'DISABLED' && selection.value.name === currentUsername) {
    formError.value = t('users.user.cantDisableSelf');
    return;
  }
  try {
    await usersState.update(selection.value.name, {
      title: userForm.title,
      email: userForm.email,
      status: userForm.status,
    });
    banner.value = t('users.user.saved');
  } catch {
    /* error in usersState.error */
  }
}

async function saveRole(): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  banner.value = null;
  try {
    await rolesState.setRole(selection.value.name, roleDraft.value);
    banner.value = t('users.role.saved', { role: t(`users.role.options.${roleDraft.value}`) });
  } catch {
    /* error in rolesState.error */
  }
}

async function deleteUser(): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  if (selection.value.name === currentUsername) {
    formError.value = t('users.user.cantDeleteSelf');
    return;
  }
  if (!await confirmAction({
    message: t('users.user.confirmDelete', { name: selection.value.name }),
    confirmLabel: t('common.delete'),
  })) return;
  const name = selection.value.name;
  try {
    await usersState.remove(name);
    selection.value = null;
    banner.value = t('users.user.deleted', { name });
  } catch { /* state.error */ }
}

async function saveTeam(): Promise<void> {
  if (selection.value?.kind !== 'team') return;
  formError.value = null;
  banner.value = null;
  try {
    await teamsState.update(selection.value.name, {
      title: teamForm.title,
      enabled: teamForm.enabled,
      members: splitLines(teamForm.membersText),
    });
    banner.value = t('users.team.saved');
  } catch { /* state.error */ }
}

async function deleteTeam(): Promise<void> {
  if (selection.value?.kind !== 'team') return;
  if (!await confirmAction({
    message: t('users.team.confirmDelete', { name: selection.value.name }),
    confirmLabel: t('common.delete'),
  })) return;
  const name = selection.value.name;
  try {
    await teamsState.remove(name);
    selection.value = null;
    banner.value = t('users.team.deleted', { name });
  } catch { /* state.error */ }
}

// ─── Create modals ──────────────────────────────────────────────────────

function openCreateUser(): void {
  newUserName.value = '';
  newUserTitle.value = '';
  newUserEmail.value = '';
  newUserPassword.value = '';
  newUserError.value = null;
  showCreateUser.value = true;
}

async function submitCreateUser(): Promise<void> {
  newUserError.value = null;
  const name = newUserName.value.trim();
  if (!name || !NAME_PATTERN_USER.test(name)) {
    newUserError.value = t('users.createUser.nameInvalid');
    return;
  }
  if (usersState.users.value.some(u => u.name === name)) {
    newUserError.value = t('users.createUser.alreadyExists', { name });
    return;
  }
  try {
    await usersState.create({
      name,
      title: newUserTitle.value.trim() || undefined,
      email: newUserEmail.value.trim() || undefined,
      password: newUserPassword.value || undefined,
    });
    showCreateUser.value = false;
    selectUser(name);
    banner.value = t('users.createUser.created', { name });
  } catch (e) {
    newUserError.value = e instanceof Error ? e.message : t('users.createUser.createFailed');
  }
}

function openCreateTeam(): void {
  newTeamName.value = '';
  newTeamTitle.value = '';
  newTeamMembersText.value = '';
  newTeamError.value = null;
  showCreateTeam.value = true;
}

async function submitCreateTeam(): Promise<void> {
  newTeamError.value = null;
  const name = newTeamName.value.trim();
  if (!name || !NAME_PATTERN_TEAM.test(name)) {
    newTeamError.value = t('users.createTeam.nameInvalid');
    return;
  }
  if (teamsState.teams.value.some(team => team.name === name)) {
    newTeamError.value = t('users.createTeam.alreadyExists', { name });
    return;
  }
  try {
    await teamsState.create({
      name,
      title: newTeamTitle.value.trim() || undefined,
      members: splitLines(newTeamMembersText.value),
    });
    showCreateTeam.value = false;
    selectTeam(name);
    banner.value = t('users.createTeam.created', { name });
  } catch (e) {
    newTeamError.value = e instanceof Error ? e.message : t('users.createTeam.createFailed');
  }
}

// ─── Set password ───────────────────────────────────────────────────────

function openSetPassword(): void {
  passwordPlaintext.value = '';
  passwordPlaintextRepeat.value = '';
  passwordError.value = null;
  showSetPassword.value = true;
}

async function submitSetPassword(): Promise<void> {
  if (selection.value?.kind !== 'user') return;
  passwordError.value = null;
  const pw = passwordPlaintext.value;
  if (!pw) {
    passwordError.value = t('users.setPassword.required');
    return;
  }
  if (pw !== passwordPlaintextRepeat.value) {
    passwordError.value = t('users.setPassword.mismatch');
    return;
  }
  try {
    await usersState.setPassword(selection.value.name, pw);
    showSetPassword.value = false;
    banner.value = t('users.setPassword.updated', { name: selection.value.name });
  } catch (e) {
    passwordError.value = e instanceof Error ? e.message : t('users.setPassword.failed');
  }
}

// ─── Helpers ────────────────────────────────────────────────────────────

function splitLines(s: string): string[] {
  return s
    .split(/[\n,]/)
    .map(x => x.trim())
    .filter(x => x.length > 0);
}

function fmt(value: unknown): string {
  if (value == null) return '—';
  if (value instanceof Date) return value.toISOString();
  return String(value);
}
</script>

<template>
  <EditorShell
    v-model:focus-zone="focusZone"
    :title="$t('users.pageTitle')"
    :breadcrumbs="breadcrumbs"
    :full-height="true"
    :show-sidebar="true"
    :show-right-panel="true"
    focus-model="auto"
    title-clickable
    wide-right-panel
    @title-click="focusZone = 'sidebar'"
  >
    <!-- ─── Sidebar ─── -->
    <template #sidebar>
      <nav class="flex flex-col gap-3 p-2">
        <section>
          <div class="flex items-center justify-between px-2 mb-1">
            <span class="text-xs uppercase text-(--v-label-secondary)">
              {{ $t('users.sidebar.usersTitle') }}
            </span>
            <VIconButton
              icon="add"
              size="sm"
              :label="$t('users.createUser.title')"
              @click="openCreateUser"
            />
          </div>
          <div class="px-2 mb-1">
            <VCheckbox
              v-model="showInternalUsers"
              :label="$t('users.sidebar.showInternalUsers')"
            />
          </div>
          <div v-if="usersState.loading.value" class="px-2 text-xs text-(--v-label-secondary)">
            {{ $t('users.loading') }}
          </div>
          <button
            v-for="u in visibleUsers"
            :key="'u-' + u.name"
            type="button"
            class="row-item"
            :class="{ 'row-item--active': isSelectedUser(u) }"
            @pointerdown.stop="focusZone = 'main'"
            @click="selectUser(u.name)"
          >
            <div class="flex items-center justify-between gap-2">
              <span class="font-mono text-sm truncate">{{ u.name }}</span>
              <span
                class="text-xs px-1.5 py-0.5 rounded"
                :class="{
                  'badge-active': u.status === 'ACTIVE',
                  'badge-disabled': u.status === 'DISABLED',
                  'badge-pending': u.status === 'PENDING',
                }"
              >{{ u.status?.toLowerCase() }}</span>
            </div>
            <div v-if="u.title || u.email" class="text-xs text-(--v-label-secondary) truncate">
              {{ u.title }}<span v-if="u.title && u.email"> · </span>{{ u.email }}
            </div>
          </button>
        </section>

        <section>
          <div class="flex items-center justify-between px-2 mb-1">
            <span class="text-xs uppercase text-(--v-label-secondary)">
              {{ $t('users.sidebar.teamsTitle') }}
            </span>
            <VIconButton
              icon="add"
              size="sm"
              :label="$t('users.createTeam.title')"
              @click="openCreateTeam"
            />
          </div>
          <div v-if="teamsState.loading.value" class="px-2 text-xs text-(--v-label-secondary)">
            {{ $t('users.loading') }}
          </div>
          <button
            v-for="team in teamsState.teams.value"
            :key="'t-' + team.name"
            type="button"
            class="row-item"
            :class="{ 'row-item--active': isSelectedTeam(team) }"
            @pointerdown.stop="focusZone = 'main'"
            @click="selectTeam(team.name)"
          >
            <div class="flex items-center justify-between gap-2">
              <span class="font-mono text-sm truncate">{{ team.name }}</span>
              <span class="text-xs text-(--v-label-secondary)">
                {{
                  team.members.length === 1
                    ? $t('users.sidebar.memberCountSingular', { count: team.members.length })
                    : $t('users.sidebar.memberCountPlural', { count: team.members.length })
                }}
              </span>
            </div>
            <div class="text-xs text-(--v-label-secondary) truncate">
              {{ team.title }}
              <span v-if="!team.enabled">{{ ' ' + $t('users.sidebar.disabledSuffix') }}</span>
            </div>
          </button>
        </section>
      </nav>
    </template>

    <!-- ─── Main ───
         {@code full-height} on EditorShell pins the main cell to
         the viewport height; the long detail forms need their own
         scroll container so they don't push past the bottom edge. -->
    <div class="h-full min-h-0 overflow-y-auto">
      <div class="p-6 flex flex-col gap-3 max-w-3xl">
      <VAlert v-if="combinedError" variant="error">
        <span>{{ combinedError }}</span>
      </VAlert>
      <VAlert v-if="banner" variant="success">
        <span>{{ banner }}</span>
      </VAlert>
      <VAlert v-if="formError" variant="error">
        <span>{{ formError }}</span>
      </VAlert>

      <VEmptyState
        v-if="!selection"
        :headline="$t('users.empty.headline')"
        :body="$t('users.empty.body')"
      />

      <!-- ─── User detail ─── -->
      <template v-else-if="selection.kind === 'user'">
        <div v-if="!selectedUser" class="text-(--v-label-secondary)">{{ $t('users.loading') }}</div>
        <template v-else>
          <VCard :title="$t('users.user.cardTitle', { name: selectedUser.name })">
            <VAlert v-if="isOwnAccount" variant="info" class="mb-3">
              <span>{{ $t('users.user.ownAccountNote') }}</span>
            </VAlert>
            <div class="flex flex-col gap-3">
              <VInput
                :model-value="selectedUser.name"
                :label="$t('users.user.nameLabel')"
                disabled
                :help="$t('users.user.nameImmutable')"
                @update:model-value="() => {}"
              />
              <VInput v-model="userForm.title" :label="$t('users.user.titleLabel')" />
              <VInput v-model="userForm.email" :label="$t('users.user.emailLabel')" type="email" />
              <VSelect
                v-model="userForm.status"
                :options="userStatusOptions"
                :label="$t('users.user.statusLabel')"
              />
              <dl class="grid grid-cols-2 gap-x-4 gap-y-1 text-sm">
                <dt class="text-(--v-label-secondary)">{{ $t('users.user.createdLabel') }}</dt>
                <dd>{{ fmt(selectedUser.createdAt) }}</dd>
              </dl>
              <div class="flex justify-between">
                <div class="flex gap-2">
                  <VButton
                    variant="danger"
                    :disabled="isOwnAccount"
                    :loading="usersState.busy.value"
                    @click="deleteUser"
                  >{{ $t('users.user.delete') }}</VButton>
                  <VButton variant="plain" @click="openSetPassword">
                    {{ $t('users.user.setPassword') }}
                  </VButton>
                </div>
                <VButton variant="primary" :loading="usersState.busy.value" @click="saveUser">
                  {{ $t('users.user.save') }}
                </VButton>
              </div>
            </div>
          </VCard>

          <!-- ─── Tenant role ─── -->
          <VCard :title="$t('users.role.cardTitle')">
            <p class="text-xs text-(--v-label-secondary) mb-3">{{ $t('users.role.intro') }}</p>
            <div class="flex flex-wrap items-end gap-3">
              <div class="w-56">
                <VSelect
                  v-model="roleDraft"
                  :options="canChangeSelectedRole
                    ? assignableRoles
                    : [{ value: selectedUserRole, label: $t(`users.role.options.${selectedUserRole}`) }]"
                  :label="$t('users.role.label')"
                  :disabled="!canChangeSelectedRole"
                />
              </div>
              <VButton
                variant="secondary"
                :disabled="!canChangeSelectedRole || roleDraft === selectedUserRole"
                :loading="rolesState.busy.value"
                @click="saveRole"
              >{{ $t('users.role.save') }}</VButton>
            </div>
            <p class="text-xs text-(--v-label-secondary) mt-2">
              {{ $t(`users.role.descriptions.${roleDraft}`) }}
            </p>
          </VCard>

          <!-- ─── User settings ─── -->
          <VCard :title="$t('users.user.settings.cardTitle')">
            <p class="text-xs text-(--v-label-secondary) mb-3">
              {{ $t('users.user.settings.intro', { name: selectedUser.name }) }}
            </p>

            <VEmptyState
              v-if="!settingsState.loading.value && settingsState.settings.value.length === 0"
              :headline="$t('users.user.settings.noSettingsHeadline')"
              :body="$t('users.user.settings.noSettingsBody')"
            />

            <ul class="flex flex-col divide-y divide-(--v-separator)">
              <li
                v-for="s in settingsState.settings.value"
                :key="s.key"
                class="setting-row"
              >
                <div class="flex items-center justify-between gap-2">
                  <span class="font-mono text-sm truncate">{{ s.key }}</span>
                  <span class="text-xs text-(--v-label-secondary)">{{ s.type }}</span>
                </div>
                <template v-if="editingKey === s.key">
                  <VInput
                    v-if="!isEncryptedSettingType(s.type)"
                    v-model="editValue"
                    :label="$t('users.user.settings.valueLabel')"
                  />
                  <VInput
                    v-else
                    v-model="editValue"
                    type="password"
                    :label="$t('users.user.settings.newPasswordLabel')"
                    :placeholder="$t('users.user.settings.passwordEmptyToClear')"
                  />
                  <VTextarea
                    v-model="editDescription"
                    :label="$t('users.user.settings.descriptionLabel')"
                    :rows="2"
                  />
                  <div class="flex justify-end gap-2 mt-1">
                    <VButton variant="plain" size="sm" @click="cancelEditUserSetting">
                      {{ $t('users.user.settings.cancel') }}
                    </VButton>
                    <VButton
                      variant="secondary"
                      size="sm"
                      :loading="settingsState.busy.value"
                      @click="saveEditUserSetting(s)"
                    >{{ $t('users.user.settings.save') }}</VButton>
                  </div>
                </template>
                <template v-else>
                  <div class="text-sm break-words">
                    <span class="text-(--v-label-secondary)">
                      {{ s.value ?? $t('users.user.settings.empty') }}
                    </span>
                  </div>
                  <div v-if="s.description" class="text-xs text-(--v-label-secondary)">{{ s.description }}</div>
                  <div class="flex justify-end gap-2 mt-1">
                    <VButton variant="plain" size="sm" @click="startEditUserSetting(s)">
                      {{ $t('users.user.settings.edit') }}
                    </VButton>
                    <VButton variant="danger" size="sm" @click="deleteUserSetting(s)">
                      {{ $t('users.user.settings.delete') }}
                    </VButton>
                  </div>
                </template>
              </li>
            </ul>

            <div class="border-t border-(--v-separator) pt-3 mt-2 flex flex-col gap-2">
              <h4 class="text-xs uppercase text-(--v-label-secondary)">
                {{ $t('users.user.settings.addTitle') }}
              </h4>
              <VInput
                v-model="newSettingKey"
                :label="$t('users.user.settings.keyLabel')"
                :placeholder="$t('users.user.settings.keyPlaceholder')"
              />
              <VSelect
                v-model="newSettingType"
                :label="$t('users.user.settings.typeLabel')"
                :options="settingTypeOptions"
              />
              <VInput
                v-if="!isEncryptedSettingType(newSettingType)"
                v-model="newSettingValue"
                :label="$t('users.user.settings.valueLabel')"
              />
              <VInput
                v-else
                v-model="newSettingValue"
                type="password"
                :label="$t('users.user.settings.passwordLabel')"
              />
              <VTextarea
                v-model="newSettingDescription"
                :label="$t('users.user.settings.descriptionOptional')"
                :rows="2"
              />
              <VButton
                variant="secondary"
                size="sm"
                icon="add"
                :disabled="!newSettingKey.trim()"
                :loading="settingsState.busy.value"
                @click="addUserSetting"
              >{{ $t('users.user.settings.add') }}</VButton>
            </div>
          </VCard>
        </template>
      </template>

      <!-- ─── Team detail ─── -->
      <template v-else-if="selection.kind === 'team'">
        <div v-if="!selectedTeam" class="text-(--v-label-secondary)">{{ $t('users.loading') }}</div>
        <template v-else>
          <VCard :title="$t('users.team.cardTitle', { name: selectedTeam.name })">
            <div class="flex flex-col gap-3">
              <VInput
                :model-value="selectedTeam.name"
                :label="$t('users.team.nameLabel')"
                disabled
                :help="$t('users.team.nameImmutable')"
                @update:model-value="() => {}"
              />
              <VInput v-model="teamForm.title" :label="$t('users.team.titleLabel')" />
              <VCheckbox v-model="teamForm.enabled" :label="$t('users.team.enabledLabel')" />
              <VTextarea
                v-model="teamForm.membersText"
                :label="$t('users.team.membersLabel')"
                :placeholder="$t('users.team.membersPlaceholder')"
                :rows="6"
                :help="splitLines(teamForm.membersText).length === 1
                  ? $t('users.team.memberHelpSingular', { count: splitLines(teamForm.membersText).length })
                  : $t('users.team.memberHelpPlural', { count: splitLines(teamForm.membersText).length })"
              />
              <dl class="grid grid-cols-2 gap-x-4 gap-y-1 text-sm">
                <dt class="text-(--v-label-secondary)">{{ $t('users.team.createdLabel') }}</dt>
                <dd>{{ fmt(selectedTeam.createdAt) }}</dd>
              </dl>
              <div class="flex justify-between">
                <VButton
                  variant="danger"
                  :loading="teamsState.busy.value"
                  @click="deleteTeam"
                >{{ $t('users.team.delete') }}</VButton>
                <VButton variant="primary" :loading="teamsState.busy.value" @click="saveTeam">
                  {{ $t('users.team.save') }}
                </VButton>
              </div>
            </div>
          </VCard>
        </template>
      </template>
      </div>
    </div>

    <!-- ─── Right panel: help ─── -->
    <template #right-panel>
      <div class="p-4 flex flex-col gap-4">
        <h3 class="text-xs uppercase text-(--v-label-secondary) mb-2">{{ $t('users.helpPanel.title') }}</h3>
        <div v-if="help.loading.value" class="text-xs text-(--v-label-secondary)">
          {{ $t('users.helpPanel.loading') }}
        </div>
        <div v-else-if="help.error.value" class="text-xs text-(--v-label-secondary)">
          {{ $t('users.helpPanel.unavailable', { error: help.error.value }) }}
        </div>
        <div v-else-if="!help.content.value" class="text-xs text-(--v-label-secondary)">
          {{ $t('users.helpPanel.empty') }}
        </div>
        <MarkdownView v-else :source="help.content.value" />
      </div>
    </template>

    <!-- ─── Create-user modal ─── -->
    <VModal v-model="showCreateUser" size="sm" :title="$t('users.createUser.title')">
      <form id="user-create-form" class="flex flex-col gap-4" @submit.prevent="submitCreateUser">
        <VAlert v-if="newUserError" variant="error">
          <span>{{ newUserError }}</span>
        </VAlert>
        <VInput
          v-model="newUserName"
          :label="$t('users.createUser.nameLabel')"
          required
          :help="$t('users.createUser.nameHelp')"
        />
        <VInput v-model="newUserTitle" :label="$t('users.createUser.titleLabel')" />
        <VInput v-model="newUserEmail" :label="$t('users.createUser.emailLabel')" type="email" />
        <VInput
          v-model="newUserPassword"
          :label="$t('users.createUser.passwordLabel')"
          type="password"
          autocomplete="new-password"
          :help="$t('users.createUser.passwordHelp')"
        />
      </form>
      <template #actions>
        <VButton variant="secondary" @click="showCreateUser = false">
          {{ $t('users.createUser.cancel') }}
        </VButton>
        <VButton
          type="submit"
          form="user-create-form"
          variant="primary"
          :loading="usersState.busy.value"
        >{{ $t('users.createUser.create') }}</VButton>
      </template>
    </VModal>

    <!-- ─── Create-team modal ─── -->
    <VModal v-model="showCreateTeam" size="sm" :title="$t('users.createTeam.title')">
      <form id="team-create-form" class="flex flex-col gap-4" @submit.prevent="submitCreateTeam">
        <VAlert v-if="newTeamError" variant="error">
          <span>{{ newTeamError }}</span>
        </VAlert>
        <VInput
          v-model="newTeamName"
          :label="$t('users.createTeam.nameLabel')"
          required
          :help="$t('users.createTeam.nameHelp')"
        />
        <VInput v-model="newTeamTitle" :label="$t('users.createTeam.titleLabel')" />
        <VTextarea
          v-model="newTeamMembersText"
          :label="$t('users.createTeam.membersLabel')"
          :placeholder="$t('users.createTeam.membersPlaceholder')"
          :rows="4"
        />
      </form>
      <template #actions>
        <VButton variant="secondary" @click="showCreateTeam = false">
          {{ $t('users.createTeam.cancel') }}
        </VButton>
        <VButton
          type="submit"
          form="team-create-form"
          variant="primary"
          :loading="teamsState.busy.value"
        >{{ $t('users.createTeam.create') }}</VButton>
      </template>
    </VModal>

    <!-- ─── Set-password modal ─── -->
    <VModal
      v-model="showSetPassword"
      size="sm"
      :title="$t('users.setPassword.title')"
      :description="$t('users.setPassword.intro', {
        name: selection?.kind === 'user' ? selection.name : '',
      })"
    >
      <form id="user-set-password-form" class="flex flex-col gap-4" @submit.prevent="submitSetPassword">
        <VAlert v-if="passwordError" variant="error">
          <span>{{ passwordError }}</span>
        </VAlert>
        <VInput
          v-model="passwordPlaintext"
          :label="$t('users.setPassword.newPasswordLabel')"
          :help="$t('users.setPassword.newPasswordHelp')"
          type="password"
          required
          autocomplete="new-password"
        />
        <VInput
          v-model="passwordPlaintextRepeat"
          :label="$t('users.setPassword.repeatPasswordLabel')"
          type="password"
          required
          autocomplete="new-password"
        />
      </form>
      <template #actions>
        <VButton variant="secondary" @click="showSetPassword = false">
          {{ $t('users.setPassword.cancel') }}
        </VButton>
        <VButton
          type="submit"
          form="user-set-password-form"
          variant="primary"
          :loading="usersState.busy.value"
        >{{ $t('users.setPassword.submit') }}</VButton>
      </template>
    </VModal>
  </EditorShell>
</template>

<style scoped>
.row-item {
  display: block;
  text-align: left;
  padding: 0.4rem 0.6rem;
  border-radius: 0.375rem;
  background: transparent;
  cursor: pointer;
  width: 100%;
  border: 1px solid transparent;
  margin-bottom: 0.15rem;
}
.row-item:hover { background: var(--v-fill); }
.row-item--active {
  background: var(--v-selection);
  color: var(--v-accent-text);
}

.badge-active   { color: var(--v-success); }
.badge-disabled { background: var(--v-fill); color: var(--v-label-secondary); }
.badge-pending  { color: var(--v-warning); }
</style>
