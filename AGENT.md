# Vancepire — Agent Guide

Entry point for coding agents. The binding rules are in [`CLAUDE.md`](CLAUDE.md) and the files under `agent/`
(German). In short: source and prompts in English, no hacks or stubs, data access through the owning service, run
`mvn install` before calling a change done, and never start test lanes that cost tokens without being asked.
