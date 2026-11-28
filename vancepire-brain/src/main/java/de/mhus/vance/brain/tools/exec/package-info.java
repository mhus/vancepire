/**
 * Exec support that stays in the brain: the sealed child environment and process launcher used
 * by the brain's own helper programs (npm for script libraries, ffmpeg and friends), the
 * isolation self-test, the exec labels and the {@code exec_stat} tool. Commands that run for an
 * agent live on the runner; see {@code de.mhus.vance.brain.tools.runner}.
 */
@NullMarked
package de.mhus.vance.brain.tools.exec;

import org.jspecify.annotations.NullMarked;
