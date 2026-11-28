/**
 * event-kit / scripts/echo.js — synchronous script event fixture.
 *
 * @description Echoes the trigger payload back to the HTTP caller
 * @version     1.0.0
 * @timeout     10s
 */
// Proves that a script event's return value reaches the HTTP caller.
// The POST body arrives under `args.payload` — the event layer mounts it
// there without unpacking it.
//
// Wrapped in an IIFE like every other Vance script: the executor takes
// the value of the last expression, so a bare top-level `return` is a
// SyntaxError.
//
// A plain string is mapped by ScriptOutcomeMapper to { value: <string> },
// which is what the response carries under `output`.

(function () {
    var payload = (args && args.payload) ? args.payload : {};
    return "echo:" + (payload.text || "");
})();
