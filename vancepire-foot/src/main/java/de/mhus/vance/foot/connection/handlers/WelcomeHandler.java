package de.mhus.vance.foot.connection.handlers;

import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.api.ws.WelcomeData;
import de.mhus.vance.foot.connection.ConnectionService;
import de.mhus.vance.foot.connection.MessageHandler;
import de.mhus.vance.foot.daemon.DaemonRegistrationService;
import de.mhus.vance.foot.ide.IntellijMcpRegistrationService;
import de.mhus.vance.foot.remote.RemoteControlService;
import de.mhus.vance.foot.session.AutoBootstrapService;
import de.mhus.vance.foot.session.TimezoneSeedService;
import de.mhus.vance.foot.ui.ChatTerminal;
import de.mhus.vance.foot.ui.Verbosity;
import de.mhus.vance.foot.ui.WindowTitleService;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Renders the Brain's first frame after a successful handshake. The server
 * provides identity (user, tenant) and capability info; we surface it as
 * {@code INFO} for the user and capture full details at {@code DEBUG}.
 */
@Component
public class WelcomeHandler implements MessageHandler {

    private final ChatTerminal terminal;
    private final ConnectionService connection;
    private final AutoBootstrapService autoBootstrap;
    private final TimezoneSeedService timezoneSeed;
    private final DaemonRegistrationService daemonRegistration;
    private final IntellijMcpRegistrationService intellijMcpRegistration;
    private final WindowTitleService windowTitle;
    private final RemoteControlService remoteControl;
    private final ObjectMapper json = JsonMapper.builder().build();

    /**
     * {@code @Lazy} on {@link ConnectionService} breaks the cycle:
     * ConnectionService → MessageDispatcher → List&lt;MessageHandler&gt;
     * → WelcomeHandler → ConnectionService.
     */
    public WelcomeHandler(ChatTerminal terminal,
                          @Lazy ConnectionService connection,
                          AutoBootstrapService autoBootstrap,
                          TimezoneSeedService timezoneSeed,
                          DaemonRegistrationService daemonRegistration,
                          IntellijMcpRegistrationService intellijMcpRegistration,
                          WindowTitleService windowTitle,
                          RemoteControlService remoteControl) {
        this.terminal = terminal;
        this.connection = connection;
        this.autoBootstrap = autoBootstrap;
        this.timezoneSeed = timezoneSeed;
        this.daemonRegistration = daemonRegistration;
        this.intellijMcpRegistration = intellijMcpRegistration;
        this.windowTitle = windowTitle;
        this.remoteControl = remoteControl;
    }

    @Override
    public String messageType() {
        return MessageType.WELCOME;
    }

    @Override
    public void handle(WebSocketEnvelope envelope) {
        WelcomeData data = json.convertValue(envelope.getData(), WelcomeData.class);
        connection.setLastWelcome(data);
        terminal.info("Welcome: tenant=" + data.getTenantId()
                + " user=" + data.getUserId()
                + (data.getDisplayName() == null ? "" : " (" + data.getDisplayName() + ")")
                + " — Brain " + data.getServer().getVersion()
                + " protocol v" + data.getServer().getProtocolVersion());
        terminal.println(Verbosity.DEBUG,
                "Server capabilities: " + data.getServer().getCapabilities()
                        + " — pingInterval=" + data.getServer().getPingInterval() + "s");
        connection.startKeepAlive(data.getServer().getPingInterval());
        windowTitle.setConnection(data.getTenantId());
        // Register IntelliJ MCP before bootstrap fires — bootstrap may
        // immediately need the IDE tools when the recipe references them.
        intellijMcpRegistration.registerIfConfigured();
        // Daemon registration runs alongside (it's a no-op when profile is
        // not 'daemon'). When profile IS 'daemon' the auto-bootstrap call
        // below short-circuits because daemon connections don't bind a
        // session — the SKIP_PROPERTY is set by the -d CLI shortcut.
        daemonRegistration.triggerAfterWelcome();
        // Re-announce on every welcome, including a reconnect that landed on a
        // different server: the remote-control roster entry is rewritten there and
        // routing follows the (unchanged) clientId, so nothing is re-addressed.
        remoteControl.triggerAfterWelcome();
        // Seed the account's display.timezone from this machine when unset
        // (only-if-absent, never overwrites an explicit choice). Runs on
        // its own executor — independent of bootstrap.
        timezoneSeed.triggerAfterWelcome();
        // After an auto-reconnect, re-adopt the exact session we were in
        // (takeover — the brain still has it bound to the dropped connection)
        // instead of running the default bootstrap, which could bind a
        // different session and orphan the one the user was working in.
        ConnectionService.ReconnectTarget resume = connection.consumePendingReconnectResume();
        if (resume != null) {
            autoBootstrap.triggerReconnectResume(resume);
        } else {
            autoBootstrap.triggerAfterWelcome();
        }
    }
}
