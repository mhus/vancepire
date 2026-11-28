package de.mhus.vance.aitest;

/**
 * The port of the in-process brain. {@code application-aitest.yaml} binds 18080 by default; a
 * machine where that port is taken (for instance by a local Kill Bill) passes
 * {@code -Dserver.port=<port>}. Everything follows that one knob: HTTP tests ({@link #HTTP}) and
 * the foot subprocess (its config is rewritten to {@link #PORT}).
 */
final class AitestPorts {

    /** Port of the brain. */
    static final String PORT = System.getProperty("server.port", "18080");

    static final String HTTP = "http://localhost:" + PORT;

    private AitestPorts() {}
}
