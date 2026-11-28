<script setup lang="ts">
/**
 * Review-state marker of a document: who last wrote the content and whether a
 * person approved it. One icon per {@code ReviewState}; the form carries the
 * meaning (never colour alone), the tooltip and {@code aria-label} spell it out.
 *
 * <p>Renders nothing only when no state came with the DTO (an older brain). The
 * origin states ({@code UNKNOWN}, {@code HUMAN}, {@code AI_EDITED}) are always
 * shown, whatever the review mode says; the mode only governs the approval
 * process. See specification/public/document-review.md §10.
 */
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import type { ReviewState } from '@vance/generated';
import { VIcon, type IconName } from '@vance/components';

const props = defineProps<{
  reviewState?: ReviewState | null;
}>();

const { t } = useI18n();

const ICON_BY_STATE: Record<ReviewState, IconName> = {
  UNKNOWN: 'review-unknown',
  HUMAN: 'review-human',
  AI_EDITED: 'review-ai',
  REVIEW_REQUESTED: 'review-pending',
  APPROVED: 'review-approved',
  REJECTED: 'review-rejected',
};

const icon = computed<IconName | null>(() =>
  props.reviewState ? ICON_BY_STATE[props.reviewState] : null,
);

const label = computed<string>(() =>
  props.reviewState ? t(`documents.review.${props.reviewState}`) : '',
);
</script>

<template>
  <span
    v-if="icon"
    :title="label"
    :aria-label="label"
    role="img"
    class="inline-flex items-center opacity-70"
  >
    <VIcon :name="icon" />
  </span>
</template>
