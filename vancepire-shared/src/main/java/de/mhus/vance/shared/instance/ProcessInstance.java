package de.mhus.vance.shared.instance;

import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Identifies this server process. A new id per start, so state a previous
 * process left behind — resource lease holders, claimed workflow tasks — is
 * recognisable as orphaned.
 */
@Component
public class ProcessInstance {

    private final String id = UUID.randomUUID().toString();

    public String id() {
        return id;
    }
}
