# Vancepire — Specification

Die Specs stammen aus Vancetope und sind auf die Teile beschränkt, die es in Vancepire noch gibt. Überarbeitet sind
[vision](public/vision.md), [addon-system](public/addon-system.md), [project-lifecycle](public/project-lifecycle.md)
und [trillian-exposure](public/trillian-exposure.md). In den übrigen können einzelne Sätze noch Gestrichenes erwähnen
(Cluster und Pods, Redis, SSO und OAuth, Apps, Admin-Shell, Quotas). **Widerspricht eine Spec dem Code, gilt der Code.**
Modulnamen heißen heute `vancepire-*` statt `vance-*`.

## Grundlagen und Querschnitt

| Dokument | Titel |
|---|---|
| [document-change-events](document-change-events.md) | Document-Change-Events |
| [engine-message-routing](engine-message-routing.md) | Engine Message Routing |
| [execution-und-persistenz](execution-und-persistenz.md) | Execution & Persistenz |
| [java-cli-modulstruktur](java-cli-modulstruktur.md) | Java CLI Client & Modulstruktur |
| [model-catalog-sync](model-catalog-sync.md) | Model-Catalog-Sync — Provider-Listen in den gebündelten Katalog |
| [multi-user-sessions](multi-user-sessions.md) | Multi-User Sessions |
| [schema-migration](schema-migration.md) | Schema Migration — MongoDB-Datenmigrationen |
| [session-groups](session-groups.md) | Session Groups |

## Subsysteme (`public/`)

| Dokument | Titel |
|---|---|
| [addon-system](public/addon-system.md) | Addon-System |
| [agent-document](public/agent-document.md) | Agent Document — `agent.md` pro Projekt |
| [agent-toolbox](public/agent-toolbox.md) | Agent-Toolbox — Gebackenes vs. Selbst-Installiertes |
| [agrajag-engine](public/agrajag-engine.md) | Agrajag (Tool-Health-Diagnose-Engine) |
| [architektur-scopes-clients](public/architektur-scopes-clients.md) | Architektur: Scopes & Clients |
| [arthur-engine](public/arthur-engine.md) | Arthur Think Engine |
| [benjy-engine](public/benjy-engine.md) | Benjy Think Engine |
| [client-protokoll-erweiterbarkeit](public/client-protokoll-erweiterbarkeit.md) | Client-Protokoll & Erweiterbarkeit |
| [cortex](public/cortex.md) | Vancetope Cortex — Spezifikation |
| [desktop-agent-tools](public/desktop-agent-tools.md) | Desktop Agent Tools |
| [doc-kind-chart](public/doc-kind-chart.md) | Document Kind `chart` |
| [doc-kind-checklist](public/doc-kind-checklist.md) | Document Kind `checklist` |
| [doc-kind-data](public/doc-kind-data.md) | Document Kind `data` |
| [doc-kind-diagram](public/doc-kind-diagram.md) | Document Kind `diagram` |
| [doc-kind-graph](public/doc-kind-graph.md) | Document Kind `graph` |
| [doc-kind-items](public/doc-kind-items.md) | Document Kinds with Items |
| [doc-kind-map](public/doc-kind-map.md) | Document Kind `map` |
| [doc-kind-mindmap](public/doc-kind-mindmap.md) | Document Kind `mindmap` |
| [doc-kind-qrcode](public/doc-kind-qrcode.md) | Document Kind `qrcode` |
| [doc-kind-questions](public/doc-kind-questions.md) | Document Kind `questions` |
| [doc-kind-records](public/doc-kind-records.md) | Document Kind `records` |
| [doc-kind-sheet](public/doc-kind-sheet.md) | Document Kind `sheet` |
| [doc-kind-slides](public/doc-kind-slides.md) | Document Kind `slides` |
| [doc-kind-tree](public/doc-kind-tree.md) | Document Kind `tree` |
| [document-encryption](public/document-encryption.md) | Dokument-Verschlüsselung (age) |
| [document-lock](public/document-lock.md) | Document Lock |
| [document-refs](public/document-refs.md) | Document References |
| [document-review](public/document-review.md) | Document Review |
| [document-versioning](public/document-versioning.md) | Document Versioning |
| [documents-channel](public/documents-channel.md) | Documents Channel — Live Presence + Changed Events |
| [eddie-engine](public/eddie-engine.md) | Eddie — Eddie Hub Engine |
| [engine-commands](public/engine-commands.md) | Engine Commands |
| [events](public/events.md) | Events |
| [execution-modes-trigger](public/execution-modes-trigger.md) | Execution Modes & Trigger |
| [fenchurch-service](public/fenchurch-service.md) | Fenchurch Image-Generation Service |
| [foot-remote-control](public/foot-remote-control.md) | Foot Remote Control |
| [foot-sandbox](public/foot-sandbox.md) | Foot Sandbox |
| [foot-tool-packs](public/foot-tool-packs.md) | Foot Tool Packs — zwei Ebenen, eine Auswahl, ein Trust-Gate |
| [ford-engine](public/ford-engine.md) | Ford Think Engine |
| [foreign-document-access](public/foreign-document-access.md) | Foreign Document Access |
| [frankie-engine](public/frankie-engine.md) | Frankie Think Engine |
| [hactar-engine](public/hactar-engine.md) | Hactar Engine — Script Executor |
| [help-system](public/help-system.md) | Help System |
| [homes](public/homes.md) | Per-Scope-HOME für Subprozesse des Brains |
| [hotblack-service](public/hotblack-service.md) | Hotblack Audio-Service (TTS, STT, Musik) |
| [how-do-i](public/how-do-i.md) | `how_do_i` Discovery-Tool |
| [image-manipulation](public/image-manipulation.md) | Image Manipulation Tools |
| [inline-and-embedded-content](public/inline-and-embedded-content.md) | Inline & Embedded Content |
| [integration-tokens](public/integration-tokens.md) | Integration Tokens |
| [integrationen-externe-systeme](public/integrationen-externe-systeme.md) | Integrationen & externe Systeme |
| [jeltz-engine](public/jeltz-engine.md) | Jeltz Think Engine |
| [kits](public/kits.md) | Project Kits |
| [knowledge-graph](public/knowledge-graph.md) | Knowledge Graph & Erkenntnisse |
| [lease-system](public/lease-system.md) | Lease-System (Resource Leases) |
| [light-llm-service](public/light-llm-service.md) | Light LLM Service |
| [live-ws](public/live-ws.md) | Live-WS (Multi-Channel WebSocket) |
| [llm-resource-management](public/llm-resource-management.md) | LLM Resource Management |
| [marvin-engine](public/marvin-engine.md) | Marvin Think Engine |
| [maximegalon-system](public/maximegalon-system.md) | Maximegalon — Anliegen mit Klärung |
| [mcp-project-access](public/mcp-project-access.md) | MCP Project Access |
| [mcp-server](public/mcp-server.md) | MCP Server |
| [mcp-tool-routing](public/mcp-tool-routing.md) | MCP & Tool-Routing |
| [megadodo-system](public/megadodo-system.md) | Megadodo — Aktivitäts-Feed pro Projekt |
| [memory-compaction](public/memory-compaction.md) | Memory Compaction |
| [memory-knowledge-management](public/memory-knowledge-management.md) | Memory & Knowledge Management |
| [nutrimat-engine](public/nutrimat-engine.md) | Nutrimat Engine (Loop-Labor) |
| [password-security](public/password-security.md) | Passwort-Sicherheit — Hashing, Policy & Brute-Force-Schutz |
| [permission-system](public/permission-system.md) | Permission-System — Rollen im Kern, Provider als Rollenquelle |
| [plan-mode](public/plan-mode.md) | Plan-Mode |
| [process-delegate](public/process-delegate.md) | `process_create_delegate` |
| [project-lifecycle](public/project-lifecycle.md) | Project Lifecycle |
| [prompt-caching](public/prompt-caching.md) | Prompt Caching |
| [prompts-and-manuals](public/prompts-and-manuals.md) | Prompts und Manuals |
| [rag](public/rag.md) | RAG (Retrieval-Augmented Generation) |
| [recipe-routing](public/recipe-routing.md) | Recipe Routing |
| [recipes](public/recipes.md) | Recipes |
| [runs-view](public/runs-view.md) | Run-Sicht |
| [scheduler](public/scheduler.md) | Scheduler |
| [script-document-api](public/script-document-api.md) | Script Document API — Spezifikation |
| [script-engine](public/script-engine.md) | Script Engine |
| [server-tools](public/server-tools.md) | Server Tools |
| [session-compact](public/session-compact.md) | Session Compact (manual) |
| [session-crop](public/session-crop.md) | Session Modify / Crop |
| [session-duplicate](public/session-duplicate.md) | Session Duplicate |
| [session-lifecycle](public/session-lifecycle.md) | Session Lifecycle |
| [setting-forms](public/setting-forms.md) | Setting Forms |
| [settings-panel](public/settings-panel.md) | Settings Panel |
| [settings-system](public/settings-system.md) | Settings System |
| [shooty](public/shooty.md) | Shooty (Guard-System) |
| [signals-channel](public/signals-channel.md) | Signals Channel — Generic Ephemeral Per-Document Signals |
| [skills](public/skills.md) | Skills |
| [slartibartfast-engine](public/slartibartfast-engine.md) | Slartibartfast Engine — Plan-Architect |
| [structure-tool](public/structure-tool.md) | Structure Tool |
| [structured-engine-output](public/structured-engine-output.md) | Structured Engine Output |
| [think-engines](public/think-engines.md) | Think Engines und Think Processes |
| [tool-availability](public/tool-availability.md) | Tool Availability |
| [trigger-actions](public/trigger-actions.md) | Trigger-Actions — Vereinheitlichtes Spawning-Modell |
| [trillian-engine](public/trillian-engine.md) | Trillian Engine |
| [trillian-exposure](public/trillian-exposure.md) | Trillian Exposure — die Agenten-Tür |
| [trillian-nature-adam](public/trillian-nature-adam.md) | Trillian Nature-A — `adam` |
| [ursahooks](public/ursahooks.md) | Ursahooks |
| [user-interaction](public/user-interaction.md) | User Interaction |
| [user-notification-channel](public/user-notification-channel.md) | User-Notification-Side-Channel |
| [user-progress-channel](public/user-progress-channel.md) | User-Progress-Channel |
| [vance-facelift](public/vance-facelift.md) | Vancetope Facelift — Spezifikation |
| [vault-access](public/vault-access.md) | Vault Access — Secret-Manager (extern oder Settings) |
| [vision](public/vision.md) | Ziel und Aufbau |
| [vogon-engine](public/vogon-engine.md) | Vogon Think Engine |
| [voice-mode](public/voice-mode.md) | Voice Mode |
| [web-ui](public/web-ui.md) | Vancetope Web-UI — Spezifikation |
| [websocket-protokoll](public/websocket-protokoll.md) | WebSocket-Protokoll |
| [wonko-engine](public/wonko-engine.md) | Wonko Think Engine |
| [work-target](public/work-target.md) | WorkTarget & Generic File/Exec Tool-Layer |
| [workflows](public/workflows.md) | Workflows |
| [wowbagger-engine](public/wowbagger-engine.md) | Wowbagger Think Engine |
| [zaphod-engine](public/zaphod-engine.md) | Zaphod Think Engine |
| [zarniwoop-service](public/zarniwoop-service.md) | Zarniwoop Service (Research / Search Provider System) |
| [zem-engine](public/zem-engine.md) | Zem (System-One-Entscheidungen) |
