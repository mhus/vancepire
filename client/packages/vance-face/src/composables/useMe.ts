import { ref, type Ref } from 'vue';
import type { MeDto } from '@vance/generated';
import { loadMe, meState } from '@/platform/me';

/**
 * The signed-in user for a view — one request (`GET /brain/{tenant}/me`)
 * carries identity, roles and UI settings.
 *
 * <p>All views share one answer (`@/platform/me`); `load` refreshes it.
 */
export interface UseMe {
  me: Readonly<Ref<MeDto | null>>;
  loading: Ref<boolean>;
  error: Ref<string | null>;
  /** Refresh; with a project the own project role comes along. */
  load: (project?: string | null) => Promise<boolean>;
}

export function useMe(): UseMe {
  const me = meState();
  const loading = ref(false);
  const error = ref<string | null>(null);

  async function load(project?: string | null): Promise<boolean> {
    loading.value = true;
    error.value = null;
    try {
      const answer = await loadMe(project);
      if (!answer) error.value = 'Failed to load the current user.';
      return answer !== null;
    } finally {
      loading.value = false;
    }
  }

  return { me, loading, error, load };
}
