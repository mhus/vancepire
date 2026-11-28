/**
 * Pieces shared by the three Ursa trigger sources — scheduler, inbound event and hook — that belong to none of
 * them. Today that is the {@link de.mhus.vance.brain.ursa.UrsaRateLimiter}; the sources keep their own packages
 * and depend on this one, never the other way round.
 */
@NullMarked
package de.mhus.vance.brain.ursa;

import org.jspecify.annotations.NullMarked;
