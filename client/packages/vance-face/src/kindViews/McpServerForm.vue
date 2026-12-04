<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  VCheckbox,
  VInput,
  VSegment,
  VSelect,
  VTextarea,
} from '@/components';
import {
  hasInlineLease,
  paramsFromState,
  stateFromParams,
  type McpAuthType,
  type McpParams,
  type McpTransport,
} from './mcpServerParams';

/**
 * Structured editor for the {@code parameters} of an {@code mcp_server}
 * tool — everything {@code McpConfig} knows.
 *
 * <p>The fields are local text state, initialised once from
 * {@code modelValue}; every edit emits freshly built parameters. Text is
 * never re-parsed into the fields while typing (an unfinished
 * {@code KEY=} line would vanish). Keys the form does not know stay as
 * they were — the JSON view shows them. The parent re-mounts the form
 * (`:key`) when it loads other parameters.
 */
const props = defineProps<{
  modelValue: McpParams;
  /** Greys every field out — the parent's read-only binding. */
  disabled?: boolean;
}>();
const emit = defineEmits<{ (e: 'update:modelValue', value: McpParams): void }>();

const { t } = useI18n();

const initial: McpParams = { ...props.modelValue };
// Refs, not reactive()/plain consts: vue-tsc (3.3.14) types every template
// binding that a v-if narrows as `.value`-access, which is only right for refs.
const leaseIsInline = computed(() => hasInlineLease(initial));
const form = ref(stateFromParams(initial));

watch(form, () => emit('update:modelValue', paramsFromState(initial, form.value)), { deep: true });

// ─── Options ───────────────────────────────────────────────────────────

const transportOptions = computed(() => [
  { value: 'http' as McpTransport, label: t('tools.mcp.transportHttp') },
  { value: 'stdio' as McpTransport, label: t('tools.mcp.transportStdio') },
]);

const authOptions = computed(() => [
  { value: 'none' as McpAuthType, label: t('tools.mcp.authNone') },
  { value: 'bearer' as McpAuthType, label: t('tools.mcp.authBearer') },
  { value: 'apiKey' as McpAuthType, label: t('tools.mcp.authApiKey') },
  { value: 'basic' as McpAuthType, label: t('tools.mcp.authBasic') },
]);
</script>

<template>
  <div class="flex flex-col gap-5">
    <!-- Connection -->
    <section class="flex flex-col gap-3">
      <h4 class="text-xs uppercase text-(--v-label-secondary)">{{ $t('tools.mcp.connection') }}</h4>
      <VSegment v-model="form.transport" :options="transportOptions" :aria-label="$t('tools.mcp.transport')" :disabled="disabled" />
      <template v-if="form.transport === 'http'">
        <VInput
          v-model="form.url"
          type="url"
          :label="$t('tools.mcp.url')"
          :help="$t('tools.mcp.urlHelp')"
          placeholder="https://mcp.example.com/mcp"
          required
          :disabled="disabled"
        />
      </template>
      <template v-else>
        <VTextarea
          v-model="form.command"
          :label="$t('tools.mcp.command')"
          :help="$t('tools.mcp.commandHelp')"
          :rows="3"
          :disabled="disabled"
        />
        <VInput v-model="form.cwd" :label="$t('tools.mcp.cwd')" :disabled="disabled" />
        <VTextarea v-model="form.env" :label="$t('tools.mcp.env')" :help="$t('tools.mcp.mapHelp')" :rows="3" :disabled="disabled" />
      </template>
    </section>

    <!-- Authentication (HTTP only) -->
    <section v-if="form.transport === 'http'" class="flex flex-col gap-3">
      <h4 class="text-xs uppercase text-(--v-label-secondary)">{{ $t('tools.mcp.authentication') }}</h4>
      <VSelect v-model="form.authType" :options="authOptions" :label="$t('tools.mcp.authType')" :disabled="disabled" />
      <template v-if="form.authType === 'bearer'">
        <VInput v-model="form.token" :label="$t('tools.mcp.token')" :help="$t('tools.mcp.secretHelp')" :disabled="disabled" />
      </template>
      <template v-else-if="form.authType === 'apiKey'">
        <div class="grid grid-cols-1 md:grid-cols-2 gap-3">
          <div><VInput v-model="form.headerName" :label="$t('tools.mcp.headerName')" placeholder="X-API-Key" :disabled="disabled" /></div>
          <div><VInput v-model="form.apiKeyValue" :label="$t('tools.mcp.apiKeyValue')" :help="$t('tools.mcp.secretHelp')" :disabled="disabled" /></div>
        </div>
      </template>
      <template v-else-if="form.authType === 'basic'">
        <div class="grid grid-cols-1 md:grid-cols-2 gap-3">
          <div><VInput v-model="form.user" :label="$t('tools.mcp.user')" :disabled="disabled" /></div>
          <div><VInput v-model="form.password" :label="$t('tools.mcp.password')" :help="$t('tools.mcp.secretHelp')" :disabled="disabled" /></div>
        </div>
      </template>
    </section>

    <!-- TLS (HTTP only) -->
    <section v-if="form.transport === 'http'" class="flex flex-col gap-3">
      <h4 class="text-xs uppercase text-(--v-label-secondary)">{{ $t('tools.mcp.tls') }}</h4>
      <VCheckbox
        v-model="form.skipVerification"
        :label="$t('tools.mcp.skipVerification')"
        :help="$t('tools.mcp.skipVerificationHelp')"
        :disabled="disabled"
      />
      <VTextarea v-model="form.trustedCaPem" :label="$t('tools.mcp.trustedCaPem')" :rows="3" :disabled="disabled" />
    </section>

    <!-- Runtime -->
    <section class="flex flex-col gap-3">
      <h4 class="text-xs uppercase text-(--v-label-secondary)">{{ $t('tools.mcp.runtime') }}</h4>
      <div class="grid grid-cols-1 md:grid-cols-2 gap-3">
        <div><VInput v-model="form.timeoutSeconds" type="number" :label="$t('tools.mcp.timeoutSeconds')" :disabled="disabled" /></div>
        <div><VInput v-model="form.initTimeoutSeconds" type="number" :label="$t('tools.mcp.initTimeoutSeconds')" :disabled="disabled" /></div>
      </div>
      <VTextarea
        v-model="form.defaultArgs"
        :label="$t('tools.mcp.defaultArgs')"
        :help="$t('tools.mcp.defaultArgsHelp')"
        :rows="3"
        :disabled="disabled"
      />
      <p v-if="leaseIsInline" class="text-xs text-(--v-label-secondary)">{{ $t('tools.mcp.leaseInline') }}</p>
      <VInput v-else v-model="form.lease" :label="$t('tools.mcp.lease')" :help="$t('tools.mcp.leaseHelp')" :disabled="disabled" />
    </section>
  </div>
</template>
