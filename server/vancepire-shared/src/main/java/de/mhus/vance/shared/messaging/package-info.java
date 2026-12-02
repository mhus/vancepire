/**
 * Live-feature messaging: the {@link de.mhus.vance.shared.messaging.MessagingService}
 * contract (pub/sub on the {@code vance:{tenant}:{channel}} topic convention and hashes with a
 * TTL) and its in-process implementation
 * {@link de.mhus.vance.shared.messaging.LocalMessagingService}.
 */
@NullMarked
package de.mhus.vance.shared.messaging;

import org.jspecify.annotations.NullMarked;
