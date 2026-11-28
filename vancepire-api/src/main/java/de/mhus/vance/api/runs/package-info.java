/**
 * Wire contract for the run view — one vocabulary for the instances of
 * every runtime that produces them: Magrathea workflow runs and plan-shaped
 * ThinkProcesses (Vogon, Marvin).
 *
 * <p>A run is the instance; the thing it runs (a workflow YAML, a
 * strategy) is the definition and lives elsewhere.
 * These types describe instances only.
 *
 * <p>Design: {@code planning/archive/runs-view.md}. Served under
 * {@code /brain/{tenant}/runs}.
 */
@NullMarked
package de.mhus.vance.api.runs;

import org.jspecify.annotations.NullMarked;
