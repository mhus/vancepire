<script setup lang="ts">
// A thin usage bar (corporate-design.md §3.3): the track is a neutral line,
// the fill takes the meaning colour. Which meaning is decided by the caller
// — this primitive only knows "calm", "warning" and "danger", so a limit that
// is nearly used up can be told apart without the caller touching colours.
import { computed } from 'vue';

type Tone = 'accent' | 'warning' | 'danger';

interface Props {
  /** Filled share, 0..100; values outside are clamped. */
  percent: number;
  tone?: Tone;
  /** What the bar measures — read out by assistive technology. */
  label: string;
}

const props = withDefaults(defineProps<Props>(), { tone: 'accent' });

const TONE_VAR: Record<Tone, string> = {
  accent: 'var(--v-accent-text)',
  warning: 'var(--v-warning)',
  danger: 'var(--v-danger)',
};

const clamped = computed<number>(() => Math.max(0, Math.min(100, props.percent)));
const fill = computed<string>(() => TONE_VAR[props.tone]);
</script>

<template>
  <div
    class="v-progress"
    role="progressbar"
    :aria-label="label"
    aria-valuemin="0"
    aria-valuemax="100"
    :aria-valuenow="clamped"
  >
    <div class="v-progress-fill" :style="{ width: `${clamped}%`, background: fill }" />
  </div>
</template>

<style scoped>
.v-progress {
  width: 100%;
  height: 6px;
  border-radius: 3px;
  overflow: hidden;
  background: var(--v-separator);
}
.v-progress-fill {
  height: 100%;
  border-radius: 3px;
  transition: width 0.2s ease;
}
</style>
