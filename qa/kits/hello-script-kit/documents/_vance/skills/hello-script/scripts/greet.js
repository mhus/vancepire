/**
 * hello-script-kit / scripts/greet.js — pure-compute marker generator.
 *
 * @description Returns a deterministic greeting + opaque marker
 * @version     1.0.0
 * @timeout     5s
 */
// Mounted as the virtual tool `skill_hello-script__greet` when the
// `hello-script` skill is active. Takes `{name: "<name>"}` as `args`,
// returns a JS object that becomes the tool-result's `value`.
//
// The `marker` field carries a deterministic, opaque token that the
// LLM cannot synthesise from the skill body alone — its presence in
// the worker's reply is the assertion the E2E test pins on.

(function () {
    var name = (args && args.name) ? String(args.name).trim() : "Welt";
    vance.log.info("hello-script greet invoked", { name: name });
    return {
        message: "Hallo " + name + " — vance hier.",
        source: "hello-script-kit",
        marker: "HELLO-SCRIPT-XF7341-" + name.toUpperCase() + "-Q3K9"
    };
})();
