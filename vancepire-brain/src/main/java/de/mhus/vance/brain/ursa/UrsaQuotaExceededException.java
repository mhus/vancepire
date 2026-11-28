package de.mhus.vance.brain.ursa;

import de.mhus.vance.brain.ursa.UrsaQuotaService.Kind;

/**
 * Activating one more scheduler, event or hook would put the project over the tenant's count quota.
 *
 * <p>Thrown only to an <em>interactive</em> writer — a tool call or a REST save — who can act on it: the message
 * names the limit and the way out. Documents that arrive another way (kit apply, restore, WebDAV) are never
 * refused; they are written as they are and the quota keeps the surplus from running instead.
 */
public class UrsaQuotaExceededException extends RuntimeException {

    private final Kind kind;
    private final int active;
    private final int limit;

    public UrsaQuotaExceededException(Kind kind, String name, int active, int limit) {
        super("Cannot activate " + kind.label() + " '" + name + "': the project already has " + active + " of "
                + limit + " active " + kind.label() + "s the tenant quota allows — disable another one, or ask an "
                + "administrator to raise '" + kind.settingKey() + "'");
        this.kind = kind;
        this.active = active;
        this.limit = limit;
    }

    public Kind kind() {
        return kind;
    }

    public int active() {
        return active;
    }

    public int limit() {
        return limit;
    }
}
