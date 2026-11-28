import { ref, type Ref } from 'vue';
import type {
  ProjectCopyReportDto,
  ProjectCopyRequest,
  ProjectCreateRequest,
  ProjectDto,
  ProjectUpdateRequest,
} from '@vance/generated';
import { brainFetch, brainFetchWithMeta } from '@vance/shared';

/** Result of a {@link useAdminProjects.create} call. */
export interface ProjectCreateResult {
  project: ProjectDto;
  /**
   * Set when the catalog kit referenced by {@code kitName} could not be
   * installed but the project was created anyway. Backend surfaces this
   * via the {@code X-Vance-Kit-Install-Error} response header.
   */
  kitInstallError: string | null;
}

/**
 * CRUD on projects. {@code archive} sets status to CLOSED, moves the project
 * into the reserved "archived" group and disposes its workspace;
 * {@code unarchive} brings it back into the group it came from.
 */
export function useAdminProjects(): {
  projects: Ref<ProjectDto[]>;
  loading: Ref<boolean>;
  busy: Ref<boolean>;
  error: Ref<string | null>;
  reload: () => Promise<void>;
  create: (req: ProjectCreateRequest) => Promise<ProjectCreateResult>;
  update: (name: string, req: ProjectUpdateRequest) => Promise<ProjectDto>;
  archive: (name: string) => Promise<ProjectDto>;
  unarchive: (name: string) => Promise<ProjectDto>;
  copy: (source: string, req: ProjectCopyRequest) => Promise<ProjectCopyReportDto>;
} {
  const projects = ref<ProjectDto[]>([]);
  const loading = ref(false);
  const busy = ref(false);
  const error = ref<string | null>(null);

  async function reload(): Promise<void> {
    loading.value = true;
    error.value = null;
    try {
      projects.value = await brainFetch<ProjectDto[]>('GET', 'admin/projects');
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to load projects.';
    } finally {
      loading.value = false;
    }
  }

  async function create(req: ProjectCreateRequest): Promise<ProjectCreateResult> {
    busy.value = true;
    error.value = null;
    try {
      const { data, response } = await brainFetchWithMeta<ProjectDto>(
        'POST', 'admin/projects', { body: req });
      const kitInstallError = response.headers.get('X-Vance-Kit-Install-Error');
      await reload();
      return { project: data, kitInstallError };
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to create project.';
      throw e;
    } finally {
      busy.value = false;
    }
  }

  async function update(name: string, req: ProjectUpdateRequest): Promise<ProjectDto> {
    busy.value = true;
    error.value = null;
    try {
      const saved = await brainFetch<ProjectDto>(
        'PUT', `admin/projects/${encodeURIComponent(name)}`, { body: req });
      await reload();
      return saved;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to update project.';
      throw e;
    } finally {
      busy.value = false;
    }
  }

  async function archive(name: string): Promise<ProjectDto> {
    busy.value = true;
    error.value = null;
    try {
      const saved = await brainFetch<ProjectDto>(
        'DELETE', `admin/projects/${encodeURIComponent(name)}`);
      await reload();
      return saved;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to archive project.';
      throw e;
    } finally {
      busy.value = false;
    }
  }

  async function unarchive(name: string): Promise<ProjectDto> {
    busy.value = true;
    error.value = null;
    try {
      const saved = await brainFetch<ProjectDto>(
        'POST', `admin/projects/${encodeURIComponent(name)}/unarchive`);
      await reload();
      return saved;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to unarchive project.';
      throw e;
    } finally {
      busy.value = false;
    }
  }

  /**
   * Creates a new project holding {@code source}'s documents and settings.
   *
   * <p>Resolves with the report even when individual documents failed — the
   * project exists at that point, so the caller shows what went wrong rather
   * than reporting the whole copy as an error.
   */
  async function copy(
    source: string, req: ProjectCopyRequest): Promise<ProjectCopyReportDto> {
    busy.value = true;
    error.value = null;
    try {
      const report = await brainFetch<ProjectCopyReportDto>(
        'POST', `admin/projects/${encodeURIComponent(source)}/copy`, { body: req });
      await reload();
      return report;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to copy project.';
      throw e;
    } finally {
      busy.value = false;
    }
  }

  return { projects, loading, busy, error, reload, create, update, archive, unarchive, copy };
}
