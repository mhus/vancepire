# Vancepire — Specification

The specs originate from Vancetope and are limited to the parts that still exist in Vancepire. Revised are
[vision](vision.md), [addon-system](addon-system.md), [project-lifecycle](project-lifecycle.md)
and [trillian-exposure](trillian-exposure.md). In the others, individual sentences may still mention removed parts
(cluster and pods, Redis, SSO and OAuth, apps, admin shell, quotas). **If a spec contradicts the code, the code wins.**
Module names are now `vancepire-*` instead of `vance-*`.

## Foundations and Cross-Cutting Topics

| Dokument | Titel |
|---|---|
| [document-change-events](document-change-events.md) | Document Change Events |
| [engine-message-routing](engine-message-routing.md) | Engine Message Routing |
| [execution-and-persistence](execution-and-persistence.md) | Execution & Persistence |
| [java-cli-module-structure](java-cli-module-structure.md) | Java CLI Client & Module Structure |
| [model-catalog-sync](model-catalog-sync.md) | Model Catalog Sync — Provider Lists into the Bundled Catalog |
| [multi-user-sessions](multi-user-sessions.md) | Multi-User Sessions |
| [schema-migration](schema-migration.md) | Schema Migration — MongoDB Data Migrations |
| [session-groups](session-groups.md) | Session Groups |

## Subsystems

| Dokument | Titel |
|---|---|
| [addon-system](addon-system.md) | Addon System |
| [agent-document](agent-document.md) | Agent Document — `agent.md` pro Projekt |
| [agent-toolbox](agent-toolbox.md) | Agent Toolbox — Baked-In vs. Self-Installed |
| [agrajag-engine](agrajag-engine.md) | Agrajag (Tool Health Diagnosis Engine) |
| [architecture-scopes-clients](architecture-scopes-clients.md) | Architecture: Scopes & Clients |
| [arthur-engine](arthur-engine.md) | Arthur Think Engine |
| [benjy-engine](benjy-engine.md) | Benjy Think Engine |
| [client-protocol-extensibility](client-protocol-extensibility.md) | Client Protocol & Extensibility |
| [cortex](cortex.md) | Vancetope Cortex — Specification |
| [desktop-agent-tools](desktop-agent-tools.md) | Desktop Agent Tools |
| [doc-kind-chart](doc-kind-chart.md) | Document Kind `chart` |
| [doc-kind-checklist](doc-kind-checklist.md) | Document Kind `checklist` |
| [doc-kind-data](doc-kind-data.md) | Document Kind `data` |
| [doc-kind-diagram](doc-kind-diagram.md) | Document Kind `diagram` |
| [doc-kind-graph](doc-kind-graph.md) | Document Kind `graph` |
| [doc-kind-items](doc-kind-items.md) | Document Kinds with Items |
| [doc-kind-map](doc-kind-map.md) | Document Kind `map` |
| [doc-kind-mindmap](doc-kind-mindmap.md) | Document Kind `mindmap` |
| [doc-kind-qrcode](doc-kind-qrcode.md) | Document Kind `qrcode` |
| [doc-kind-questions](doc-kind-questions.md) | Document Kind `questions` |
| [doc-kind-records](doc-kind-records.md) | Document Kind `records` |
| [doc-kind-sheet](doc-kind-sheet.md) | Document Kind `sheet` |
| [doc-kind-slides](doc-kind-slides.md) | Document Kind `slides` |
| [doc-kind-tree](doc-kind-tree.md) | Document Kind `tree` |
| [document-encryption](document-encryption.md) | Document Encryption (age) |
| [document-lock](document-lock.md) | Document Lock |
| [document-refs](document-refs.md) | Document References |
| [document-review](document-review.md) | Document Review |
| [document-versioning](document-versioning.md) | Document Versioning |
| [documents-channel](documents-channel.md) | Documents Channel — Live Presence + Changed Events |
| [eddie-engine](eddie-engine.md) | Eddie — Eddie Hub Engine |
| [engine-commands](engine-commands.md) | Engine Commands |
| [events](events.md) | Events |
| [execution-modes-trigger](execution-modes-trigger.md) | Execution Modes & Trigger |
| [fenchurch-service](fenchurch-service.md) | Fenchurch Image-Generation Service |
| [foot-remote-control](foot-remote-control.md) | Foot Remote Control |
| [foot-sandbox](foot-sandbox.md) | Foot Sandbox |
| [foot-tool-packs](foot-tool-packs.md) | Foot Tool Packs — Two Levels, One Selection, One Trust Gate |
| [ford-engine](ford-engine.md) | Ford Think Engine |
| [foreign-document-access](foreign-document-access.md) | Foreign Document Access |
| [frankie-engine](frankie-engine.md) | Frankie Think Engine |
| [hactar-engine](hactar-engine.md) | Hactar Engine — Script Executor |
| [help-system](help-system.md) | Help System |
| [homes](homes.md) | Per-Scope HOME for Brain Subprocesses |
| [hotblack-service](hotblack-service.md) | Hotblack Audio Service (TTS, STT, Music) |
| [how-do-i](how-do-i.md) | `how_do_i` Discovery Tool |
| [image-manipulation](image-manipulation.md) | Image Manipulation Tools |
| [inline-and-embedded-content](inline-and-embedded-content.md) | Inline & Embedded Content |
| [integration-tokens](integration-tokens.md) | Integration Tokens |
| [integrations-external-systems](integrations-external-systems.md) | Integrations & External Systems |
| [jeltz-engine](jeltz-engine.md) | Jeltz Think Engine |
| [kits](kits.md) | Project Kits |
| [knowledge-graph](knowledge-graph.md) | Knowledge Graph & Insights |
| [lease-system](lease-system.md) | Lease System (Resource Leases) |
| [light-llm-service](light-llm-service.md) | Light LLM Service |
| [live-ws](live-ws.md) | Live WS (Multi-Channel WebSocket) |
| [llm-resource-management](llm-resource-management.md) | LLM Resource Management |
| [marvin-engine](marvin-engine.md) | Marvin Think Engine |
| [maximegalon-system](maximegalon-system.md) | Maximegalon — Concerns with Clarification |
| [mcp-project-access](mcp-project-access.md) | MCP Project Access |
| [mcp-server](mcp-server.md) | MCP Server |
| [mcp-tool-routing](mcp-tool-routing.md) | MCP & Tool Routing |
| [megadodo-system](megadodo-system.md) | Megadodo — Activity Feed per Project |
| [memory-compaction](memory-compaction.md) | Memory Compaction |
| [memory-knowledge-management](memory-knowledge-management.md) | Memory & Knowledge Management |
| [nutrimat-engine](nutrimat-engine.md) | Nutrimat Engine (Loop Lab) |
| [password-security](password-security.md) | Password Security — Hashing, Policy & Brute-Force Protection |
| [permission-system](permission-system.md) | Permission System — Roles in the Core, Providers as Role Source |
| [plan-mode](plan-mode.md) | Plan Mode |
| [process-delegate](process-delegate.md) | `process_create_delegate` |
| [project-lifecycle](project-lifecycle.md) | Project Lifecycle |
| [prompt-caching](prompt-caching.md) | Prompt Caching |
| [prompts-and-manuals](prompts-and-manuals.md) | Prompts and Manuals |
| [rag](rag.md) | RAG (Retrieval-Augmented Generation) |
| [recipe-routing](recipe-routing.md) | Recipe Routing |
| [recipes](recipes.md) | Recipes |
| [runs-view](runs-view.md) | Runs View |
| [scheduler](scheduler.md) | Scheduler |
| [script-document-api](script-document-api.md) | Script Document API — Specification |
| [script-engine](script-engine.md) | Script Engine |
| [server-tools](server-tools.md) | Server Tools |
| [session-compact](session-compact.md) | Session Compact (manual) |
| [session-crop](session-crop.md) | Session Modify / Crop |
| [session-duplicate](session-duplicate.md) | Session Duplicate |
| [session-lifecycle](session-lifecycle.md) | Session Lifecycle |
| [setting-forms](setting-forms.md) | Setting Forms |
| [settings-panel](settings-panel.md) | Settings Panel |
| [settings-system](settings-system.md) | Settings System |
| [shooty](shooty.md) | Shooty (Guard-System) |
| [signals-channel](signals-channel.md) | Signals Channel — Generic Ephemeral Per-Document Signals |
| [skills](skills.md) | Skills |
| [slartibartfast-engine](slartibartfast-engine.md) | Slartibartfast Engine — Plan Architect |
| [structure-tool](structure-tool.md) | Structure Tool |
| [structured-engine-output](structured-engine-output.md) | Structured Engine Output |
| [think-engines](think-engines.md) | Think Engines and Think Processes |
| [tool-availability](tool-availability.md) | Tool Availability |
| [trigger-actions](trigger-actions.md) | Trigger Actions — Unified Spawning Model |
| [trillian-engine](trillian-engine.md) | Trillian Engine |
| [trillian-exposure](trillian-exposure.md) | Trillian Exposure — the Agent Door |
| [trillian-nature-adam](trillian-nature-adam.md) | Trillian Nature-A — `adam` |
| [ursahooks](ursahooks.md) | Ursahooks |
| [user-interaction](user-interaction.md) | User Interaction |
| [user-notification-channel](user-notification-channel.md) | User Notification Side Channel |
| [user-progress-channel](user-progress-channel.md) | User Progress Channel |
| [vance-facelift](vance-facelift.md) | Vancetope Facelift — Specification |
| [vault-access](vault-access.md) | Vault Access — Secret Manager (External or Settings) |
| [vision](vision.md) | Goal and Structure |
| [vogon-engine](vogon-engine.md) | Vogon Think Engine |
| [voice-mode](voice-mode.md) | Voice Mode |
| [web-ui](web-ui.md) | Vancetope Web UI — Specification |
| [websocket-protocol](websocket-protocol.md) | WebSocket Protocol |
| [wonko-engine](wonko-engine.md) | Wonko Think Engine |
| [work-target](work-target.md) | WorkTarget & Generic File/Exec Tool-Layer |
| [workflows](workflows.md) | Workflows |
| [wowbagger-engine](wowbagger-engine.md) | Wowbagger Think Engine |
| [zaphod-engine](zaphod-engine.md) | Zaphod Think Engine |
| [zarniwoop-service](zarniwoop-service.md) | Zarniwoop Service (Research / Search Provider System) |
| [zem-engine](zem-engine.md) | Zem (System One Decisions) |
