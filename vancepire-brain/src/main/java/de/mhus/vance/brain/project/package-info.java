/**
 * Project orchestration on the brain side: start, stop and lifecycle. Wraps the persistence-level
 * {@link de.mhus.vance.shared.project.ProjectService} with brain-only policy (what is started, and
 * how project-scoped assets are cleaned up).
 */
@NullMarked
package de.mhus.vance.brain.project;

import org.jspecify.annotations.NullMarked;
