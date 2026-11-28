# LLM-Verbrauch an einer Naht erfassen statt an jeder Aufrufstelle

Status: **gebaut** (2026-08-23), `./wb build` grün, IT-Lane grün.
Produkt-Wahrheit: `specification/public/llm-resource-management.md` §9.

**Zwei Stellen, an denen der Code den Entwurf widerlegt hat** — beide unten im Text korrigiert:

1. `AiChatOptions.tenantId/projectId` **bleiben**. §3 wollte sie als Dopplung streichen; sie sind keine.
   `EngineChatFactory:129` lässt `projectId` bei einem tenant-gepinnten Process bewusst leer, damit der
   Modell-Katalog auf derselben Ebene auflöst wie der Endpunkt — die Abrechnung muss das Projekt
   trotzdem nennen. Katalog-Scope und Zahlungspflicht sind verschiedene Fragen.
2. **Embeddings werden gebucht, aber nicht bepreist.** `ModelCatalog.lookup` filtert auf
   `kind: chat`; es gibt keinen Embedding-Pfad. Statt einen Satz zu erfinden tragen die Zeilen echte
   Token und keinen Preis und landen im `unpricedCalls`-Ausweis. Katalog-Dimension für Embeddings ist
   Folgearbeit.

Der Ledger `llm_usage_records` wird heute von **den Aufrufern** geschrieben. Wer nicht schreibt, taucht
nicht auf — und das sind mehr, als man denkt. Dieser Plan verlegt die Buchung an die Stelle, an der der
Call tatsächlich passiert, und macht die Zuordnung zum Pflichtparameter statt zum optionalen Feld.

## 0. Befund

Zwei Schreiber: `LlmCallTracker.persistUsage` (Engine-Pfad) und `LightLlmServiceImpl.persistUsage`
(`engineName=_light`). Alles daran vorbei ist unsichtbar. Audit vom 2026-08-23:

**Gar nicht erfasst:**

| Pfad | Stelle | Umfang |
|---|---|---|
| `JeltzEngine` | `jeltz/JeltzEngine.java:266` | Schema-Retry-Loop, bis `maxAttempts` Calls |
| `AgrajagEngine` | `agrajag/engine/AgrajagEngine.java:297,314` | Probe-Loop, bis `maxProbes+1` Calls |
| `DefaultLlmTriageStage` | `eddie/triage/DefaultLlmTriageStage.java:94,109` | ein Call **pro Worker-Reply** |
| `ScriptCortexDeepValidateService` | `script/cortex/…:90,98` | `chat.ask(...)` |
| RAG-Embeddings | `rag/RagService.java:181,230,312` | im Ledger nicht vorgesehen |
| Fenchurch-Bilder | `image_call_records` | geschrieben, aber **kein Leser** im Report |

Jeltz wiegt am schwersten, weil **Magratheas `agent_task` genau darauf zielt** (`AgentTaskExecutor.java:39`
dokumentiert `recipe: jeltz` als Standardfall). Magrathea hat keinen eigenen LLM-Call — es spawnt Engines.
Ursa ebenso: Trigger laufen über `ActionExecutor` (spawn → Engine, script → `vance.llm` → LightLlm,
workflow → Magrathea). Beide sind also genau so gut erfasst wie die Ziel-Engine, und bei Jeltz heißt das:
gar nicht.

**Erfasst, aber falsch:**

- **Cache-Tokens hart `0`** (`LlmCallTracker.java:220-221`, `LightLlmServiceImpl.java:~455`), obwohl
  `AnthropicTokenUsage` sie über `CacheAwareTokenUsage` liefert und `LlmTraceRecorder:133` sie zwei
  Zeilen weiter schon liest. Cache-Tokens sind laut Interface-Doku **additiv** zu `inputTokenCount` →
  bei Prompt-Caching fehlt der Großteil des Inputs. Die vier Cache-Spalten im Report sind dauerhaft leer.
- **Abgebrochene Streams fallen raus** — der Record steht *nach* `done.get(...)`
  (`StructuredActionEngine.java:1594`, gleiches Muster in Ford/Frankie/Trillian).
- **Retries und Chain-Fallbacks zählen gar nicht.** Abgerechnet wird nur der Gewinner. Ein 429-Sturm, der
  dreimal den vollen Prompt hochgeschickt hat, ist unsichtbar.
- **33 von 72 gebündelten Chat-Modellen haben keinen `pricing:`-Block** — u.a. `claude-opus-4` und
  `claude-haiku-4-5`. Deren Calls landen mit `costTotal=0` und werden stumm in eine Summe addiert, die
  wie ein Gesamtbetrag aussieht. Daten-, kein Codeproblem — aber es muss sichtbar werden (§12).
- **Fook bucht in `_vance`** (`FookService.java:496`, Fallback `:519`) — Folge der zentralen Triage, keine
  Erfassungslücke. Bleibt so.

## 1. Der Schnitt: Messpunkt vs. Besitzer

Zwei Fragen, die getrennt gehören:

**Wo gemessen wird** ist nicht frei. Nur in der Modell-Kette existieren Tokenzahlen, Laufzeit, die
Realität pro Versuch und das tatsächlich antwortende Modell. Jede Buchung weiter oben ist eine
Rekonstruktion.

**Wer die Buchung besitzt** ist frei — und gehört nicht in eine Klasse, die schon etwas anderes tut.

## 2. Warum nicht auf dem bestehenden Trace-Hook

`AiChatOptions.llmTraceWriter` ist formal dasselbe Muster: ein Per-Roundtrip-Hook, den `LoggingChatModel`
feuert (`:70/76`), auch bei `response == null`. Trotzdem ist Mitreiten die schwächere Lösung:

1. `LlmUsageDocument:17-19` sagt es selbst: *„Always-on (no setting required) … without depending on the
   opt-in `tracing.llm` channel."* Die Entscheidung ist getroffen — der Ledger darf nicht am
   Trace-Schalter hängen.
2. Der Hook ist **call-site-gesetzt**: nur `EngineChatFactory:146` und `LightLlmServiceImpl:355` setzen
   ihn — exakt die zwei Stellen, die heute auch buchen. Er nähme Jeltz und Agrajag mit (die gehen über
   die Factory), aber Triage und Deep-Validate bauen direkt über `aiModelService.createChat`. Dieselbe
   strukturelle Schwäche, nur verschoben.
3. `LoggingChatModel` macht schon drei Dinge (Trace-Log, Char-Metriken, Trace-Persistenz).

## 3. `CallAttribution` als Pflichtparameter

Der eigentliche Hebel gegen „wir stopfen immer nur Löcher" ist nicht der Ort, sondern die **Pflicht**.

**Ein Objekt, nicht sechs Parameter** — und dasselbe Objekt über die ganze Kette, vom Aufrufer bis in
den Ledger-Write. Deshalb liegt es in **`vance-shared`** (`de.mhus.vance.shared.llmusage`), nicht in
`brain.ai`: `LlmUsageService` sitzt in shared und muss es lesen können. Läge es in brain, würde es an der
Modulgrenze in Einzelfelder zerlegt — und genau da entstehen die Abweichungen (heute setzt
`LlmCallTracker` `providerType(null)`, `LightLlmServiceImpl` setzt es).

```java
/** Wem ein LLM-Call zugeschrieben wird. Kein Feld optional-by-accident. */
public record CallAttribution(
        String tenantId,
        @Nullable String projectId,
        @Nullable String sessionId,
        @Nullable String processId,
        String engineName,          // ENGINE_LIGHT für prozesslose Calls
        @Nullable String recipeName) {

    public static CallAttribution ofProcess(ThinkProcessDocument p, String engineName) { … }
    public static CallAttribution light(String tenantId, @Nullable String projectId,
                                        @Nullable String processId, String recipeName) { … }
}
```

Signatur: `createChat(config, options, attribution)` — an `AiModelProvider`, an
`AbstractChatProvider.createChat` (das `final`-Template, die sechs Provider erben es) und an die vier
`AiModelService.createChat`-Überladungen. Ein Aufrufer, der nichts angibt, ist damit ein
**Compile-Fehler**, keine fehlende Zeile. Als optionales Feld in `AiChatOptions` wäre in einem Jahr
wieder eine Engine dran vorbei — das ist die Erfahrung aus genau diesem Audit.

**Korrigiert gegenüber dem Entwurf:** `AiChatOptions.tenantId/projectId` (`:246-252`) sehen aus wie
dieselbe Information, sind es aber nicht, und **bleiben deshalb**. Sie sagen, gegen welche Ebene
`modelCatalog.lookupOrDefault` auflöst — und `EngineChatFactory:129` lässt `projectId` bei einem
tenant-gepinnten Process (`params.aiScope: tenant`) **absichtlich** leer, damit Endpunkt und Katalog von
derselben Ebene gelesen werden. Die Abrechnung muss trotzdem sagen, welches Projekt die Tokens verbraucht
hat. Sie zusammenzulegen hätte entweder das Pinning gebrochen oder die Buchung verfälscht.

Aufrufstellen von `AiModelService.createChat`, die Attribution mitgeben müssen — **fünf**:
`EngineChatFactory:95`, `LightLlmServiceImpl:386`, `MemoryCompactionService:458`,
`ScriptCortexDeepValidateService:90`, `DefaultLlmTriageStage:94`.

**Das Objekt reist ungeöffnet weiter.** `LlmUsageService.UsageWrite` trägt heute sechs lose
Identitätsfelder (`tenantId`, `projectId`, `sessionId`, `processId`, `recipeName`, `engineName`) im
Builder — die werden durch **ein** `attribution`-Feld ersetzt. Sonst wird das Objekt an der ersten
Grenze wieder ausgepackt und die Nachlässigkeiten kommen zurück. Dieselbe Regel für die `UsageSink`-Naht:

```java
public interface UsageSink {
    void onCall(CallAttribution attribution, UsageMeasurement measurement);
}

/** Was der Call verbraucht hat — reine Messung, keine Identität. */
public record UsageMeasurement(
        ModelInfo model, UsageKind kind, Outcome outcome, int attempt,
        int tokensIn, int tokensOut, int cacheReadTokens, int cacheWriteTokens,
        long durationMs) {}
```

Zwei Objekte, zwei Fragen: **wer** war das, **was** hat es gekostet. Der Decorator kennt die Messung,
der Aufrufer die Identität — keins von beidem muss das andere zerlegen.

**Das Mongo-Dokument bleibt flach.** `LlmUsageDocument` behält `tenantId`/`projectId`/… als
Top-Level-Felder — die drei Compound-Indizes (`:41-51`) und jedes `$match` im Report hängen daran. Die
Attribution wird beim Schreiben ausgerollt; das ist der eine Ort, an dem das legitim ist, weil es die
Persistenzform ist und nicht eine weitere Durchreiche.

## 4. Eigener Decorator, kein Service zum Rufen

Die Bauform ist der Punkt: **ein Decorator in der Kette**, nicht ein Service, den Aufrufer rufen. Ein
Service, den man rufen muss, ist wieder eine Stelle, die jemand vergisst.

```
StandardAiChat.wrapSync / wrapStreaming:

  Sanitizing?  →  Resilient  →  [ UsageAccounting ]  →  Logging  →  raw provider model
                  (Retry/Chain)   NEU, immer an        (Trace, opt-in)
```

`UsageAccountingChatModel` + `UsageAccountingStreamingChatModel`, gestapelt in
`StandardAiChat.java:143-145` / `:192-194` neben `LoggingChatModel` — **nicht nullable**, kein Schalter,
eine Verantwortung, eigener Test.

Der Platz **innerhalb** von `ResilientChatModel` ist die tragende Entscheidung. Was dadurch ohne
Zusatzarbeit richtig wird:

- **Cache-Tokens** — die rohe `TokenUsage` liegt hier vor, `usage instanceof CacheAwareTokenUsage` ist
  derselbe Zweizeiler wie in `LlmTraceRecorder:133`. Befund erledigt.
- **Fehlversuche und abgebrochene Streams** — der Decorator sieht den `catch`-Zweig, wie
  `LoggingChatModel:53-62` heute schon.
- **Jeder Versuch einzeln.** Ein Retry, der Tokens verbrannt hat, bekommt eine eigene Zeile.
- **Chain-Fallbacks** — `ChainedAiChat:82` baut jeden Eintrag über `createChat(e.config(), options)`,
  also trägt jeder Eintrag seinen eigenen Decorator mit seinem eigenen Modellnamen und seinem eigenen
  Preis-Snapshot. Der `syncAnsweredBy`-Umweg, den LightLlm sich dafür gebaut hat, wird für die
  Abrechnung überflüssig.

**Preis-Snapshot einmal binden statt pro Zeile auflösen.** `ModelInfo` ist in
`AbstractChatProvider.createChat` bereits aufgelöst (Zeile ~80) und wandert in den Decorator. Heute
lösen `LlmCallTracker.resolveModelInfo` und `LightLlmServiceImpl.persistUsage` das je einzeln und
unterschiedlich auf.

**Naht zum Ledger:** ein schmales `UsageSink`-Interface in `de.mhus.vance.brain.ai`, Impl als
`@Component`, das `LlmUsageService` kapselt. Die Provider bekommen es als vierten Konstruktor-Parameter
(neben `modelCatalog`, `responseSanitizer`, `messageParserRegistry`) — mechanisch in den sechs Provider-
Klassen. Damit hängt das `ai`-Package nicht an der Ledger-Form und der Decorator ist mit einem Fake
testbar.

**Der Decorator wirft nie.** Gleiche Regel wie `safeRecord` — eine Buchhaltungspanne darf keinen Turn
kippen.

Namensgebung bewusst beschreibend (`UsageAccounting…`, `UsageSink`): das hier ist ein **Bestand**, kein
Akteur mit eigenem Antrieb — kein HHGTTG-Codename.

## 5. Entity: generalisieren statt neu anlegen

Eine zweite Collection bräuchte einen zweiten Leser im Report und eine Zusammenführung. Genau das ist
das Problem, das `image_call_records` heute hat: die Zeilen existieren, `LlmUsageReportService` liest nur
`llm_usage_records`, also sind Bildkosten unsichtbar. Nicht nachbauen.

Additiv an `LlmUsageDocument`:

| Feld | Werte | Warum |
|---|---|---|
| `kind` | `chat` \| `embedding` \| `image` | damit Embeddings und Bilder in denselben Ledger können und Insights **einen** Leser behält |
| `outcome` | `success` \| `failed` | wir schreiben ab jetzt Fehlversuche mit; ohne das sieht ein 429-Sturm aus wie echte Nutzung |
| `attempt` | int | welcher Versuch innerhalb eines Roundtrips |

Beide nullable → **keine Schema-Migration**, Altzeilen lesen als „unbekannt", die drei bestehenden
Compound-Indizes (`LlmUsageDocument:41-51`) bleiben gültig.

Report-Seite: `LlmUsageReportService` filtert per Default auf `outcome != failed` für die Kostenzahl,
weist Fehlversuche aber separat aus — sonst wird die Zahl durch den Fix *schlechter* statt besser.

## 6. Verdichtung: zwei Ebenen, zwei Lebensdauern

Anderthalb Jahre Einzelzeilen sind zu viel — und der Fix macht es schlimmer (Fehlversuche, jeder Retry,
in Phase 2 Embeddings). Die Wahl ist aber **nicht** „live kumulieren" *oder* „nachts verdichten":
**beides gleichzeitig schreiben, verschieden lange aufheben.**

### Warum kein Nacht-Job

Nachträgliches Verdichten sieht billig aus und zieht Gerät nach: einen Scheduler, ein **Lease** (wir sind
multi-pod — sonst verdichten drei Pods denselben Tag), einen Watermark, Nachhol-Logik für die Nacht ohne
laufenden Pod, Idempotenz gegen den Doppellauf. Und dauerhaft einen Report, der **zwei Quellen vereint**,
weil „heute" noch nicht verdichtet ist. Das letzte ist der eigentliche Preis: die Sonderbehandlung von
heute geht nie wieder weg.

### Race-Conditions bei der Live-Kumulation gibt es nicht

Der genannte Nachteil von Weg 1 löst sich in Mongo auf. `$inc` auf ein Dokument ist atomar, auch über
Pods hinweg:

```java
mongoTemplate.upsert(
        Query.query(Criteria.where("_id").is(bucketId)),
        new Update()
                .inc("tokensIn", in).inc("tokensOut", out)
                .inc("cacheReadTokens", cr).inc("cacheWriteTokens", cw)
                .inc("costTotal", cost).inc("calls", 1)
                .setOnInsert("tenantId", a.tenantId())
                .setOnInsert("expiresAt", expiry),
        LlmUsageDailyDocument.class);
```

`bucketId` **ist** der Schlüssel, deterministisch gehasht — dasselbe Muster wie Jaglans
`ext_+sha256(...)`. Kein Lost-Update. Es bleibt genau ein Rennen: zwei Pods legen dasselbe Dokument
gleichzeitig **an** (E11000). Mongo dokumentiert das für Upserts, die Antwort ist ein einziger Retry, der
dann in den `$inc`-Zweig fällt. `mongoTemplate.upsert` + `Update().inc(...)` ist im Baum etabliert
(`JaglanShellService:550`, `UserService:319`) und laut CLAUDE.md „Atomare Operationen" genau der
vorgesehene Weg.

### Der Schlüssel

`(tenantId, day, projectId, caller, recipeName, providerModel, currency, kind)`

**`caller` statt `engineName`.** „Engine label" stimmt schon heute nicht: LightLlm schreibt das
synthetische `_light`, das ist keine Engine. **Nicht** `source` — das Wort ist in diesem Baum dreifach
belegt (Zarniwoop-Quellen, Centauri-Ströme, Jaglans `MountedSource`) und meint dort die Gegenrichtung:
fremde Daten, die hereinkommen. `caller` sagt, was gemeint ist — wer den Call abgesetzt hat.

**`outcome` gehört nicht in den Schlüssel**, sondern als zweite Zählergruppe ins selbe Dokument
(`callsFailed`, `tokensInFailed`, …). Halbiert die Zeilen und beantwortet die übliche Frage — was hat es
gekostet, wie viel ging schief — ohne Join. `attempt` fällt im Aggregat ganz weg; dort zählt nur, wie oft.

**Der Preis-Snapshot verschwindet aus dem Aggregat.** Kosten sind additiv, Raten nicht: ändert sich der
Preis mitten am Tag, gäbe es für die Zeile keinen einen richtigen Wert. Summiert werden die schon
berechneten `cost*`-Beträge; die Rate bleibt Sache der Detailzeile.

**Der Tag ist UTC.** Vorverdichtung nimmt die Freiheit, später auf eine andere Zeitzone zu schneiden —
das muss ausgesprochen sein. Vertretbar, weil das junge Fenster (Detailzeilen, §7) beliebig schneidbar
bleibt; nur Historie jenseits davon liegt auf UTC-Tagen fest.

### Was die Detailzeile weiter kann

Drill-down auf `sessionId`/`processId`, Retry- und Fehler-Einzelheiten, „warum hat dieser Turn 200k Token
gezogen". Das ist **Diagnose, kein Geld** — und darf deshalb kurz leben.

Struktureller Gewinn daraus: das „always-on, no setting required" wandert von der Detailzeile auf die
Tagesbilanz. Die Detailzeile darf jetzt abschaltbar sein, ohne dass die Abrechnung Lücken bekommt — was
vorher nicht ging, weil sie die Abrechnung *war*.

### Der Report wird dadurch einfacher

`LlmUsageReportService` aggregiert nicht mehr über Millionen Einzelzeilen, sondern summiert Buckets. Alle
fünf Endpunkte sind Projektionen **desselben** Schlüssels: `summary` (day), `by-project`, `by-model`
(providerModel), `by-engine` → `by-caller`, `by-recipe`. Kein Union über zwei Quellen, weil die
Tagesbilanz auch für heute vollständig ist.

## 7. Retention: zwei Fristen an zwei Ebenen

Konvention wie im Haus: `expiresAt` pro Write aus der Settings-Kaskade, geerntet vom Mongo-TTL-Monitor
(`MegadodoEventDocument:89-91`, `MegadodoService:43-48`).

| Ebene | Setting | Property-Default | Warum |
|---|---|---|---|
| Tagesbilanz `llm_usage_daily` | `usage.retentionDays` | `vance.usage.retention-days:0` (für immer) | winzig, und das ist die Abrechnung. Wer räumen will, setzt eine Zahl |
| Detail, `outcome=success` | `usage.detailRetentionDays` | `vance.usage.detail-retention-days:60` | Diagnosefenster |
| Detail, `outcome=failed` | `usage.detailRetentionDaysFailed` | `vance.usage.detail-retention-days-failed:14` | Volumentreiber mit kurzer Halbwertszeit |

**Tri-State jetzt vollständig — aber nur auf der Detailebene:** `> 0` Tage, `0` = für immer, `< 0` = gar
nicht schreiben. Genau die Freiheit, die vorher nicht ging. Für die Tagesbilanz bleibt es bi-state,
negativ wird auf `0` geklemmt: Abrechnung dreht man nicht per Zahl ab. Beide unter `MAX_RETENTION_DAYS`
(3650) geklemmt, analog `MegadodoService:57`.

`expiresAt` wird beim Schreiben berechnet; eine Setting-Änderung wirkt nur auf neue Zeilen. Bei der
Tagesbilanz heißt das `setOnInsert` mit einem aus dem **Tag** abgeleiteten Datum (`day + retention`) —
nicht aus „jetzt". Sonst schöbe jeder `$inc` das Ablaufdatum weiter und ein vielbenutzter Tag reifte nie.

TTL-Indizes `usage_daily_ttl_idx` und `usage_ttl_idx` (`expireAfterSeconds = 0`); kollidieren nicht mit
den bestehenden Compound-Indizes.

**Der Report muss den Rand der Detailebene benennen.** Die Kostenzahl reicht beliebig weit zurück, der
Drill-down nicht. `UsageReportDto` bekommt ein `detailHorizon`: das älteste `createdAt` in
`llm_usage_records`, gelesen als `min()` über `tenant_createdAt_idx` — nicht aus dem Setting gerechnet,
das würde nach jeder Änderung lügen. Die Insights-Sicht schreibt „vor dem TT.MM.JJJJ nur noch
Tagessummen", statt einen leeren Drill-down anzubieten.

Für Phase 2 derselbe Volumen-Gedanke: Embeddings buchen **pro `embedAll`-Batch**, nicht pro Chunk — ein
Ingest von 2000 Chunks ist ein Kostenereignis, keine 2000.

## 8. Was oben bleibt

`LlmCallTracker` behält den HUD: `emitMetrics`/`MetricsPayload` und die In-Memory-`Snapshot`-Zähler, die
der Tool-Decorator und Marvin/Vogon für Deltas lesen. Das braucht das `ThinkProcessDocument` und ist UI,
keine Abrechnung.

**Der Umbau ist kleiner als er klingt:** die 14 `llmCallTracker.record(...)`-Aufrufstellen bleiben
unangetastet. Entfernt werden zwei Methoden — `LlmCallTracker.persistUsage` und
`LightLlmServiceImpl.persistUsage`.

Folge: Jeltz und Agrajag bekommen weiterhin **keinen** HUD. Das ist eine separate, viel kleinere Lücke —
sie kostet kein Geld und gehört nicht in diesen PR.

## 9. Was der Schnitt nicht löst

- **Embeddings** und **Bilder** laufen nicht über `ChatModel`. Gleiches Prinzip, je eine eigene Naht
  (`RagService.modelFor`, Fenchurch-Provider). Phase 2.
- **Fook** bucht weiter in `_vance`. Produktentscheidung.
- **Provider ohne Usage-Meldung** erzeugen weiter keine Token-Zahlen. Mit `outcome`/`attempt` bekommen
  sie aber wenigstens eine Zeile mit Call-Zählung — der heutige Guard
  (`if (dTokensIn <= 0 && dTokensOut <= 0) return`) fällt damit weg.

## 10. Phasen

**Phase 1 — Chat-Pfad (dieser PR)**

1. `CallAttribution` in `de.mhus.vance.shared.llmusage` (damit Aufrufer **und** Ledger dasselbe Objekt
   sehen); `ENGINE_LIGHT` bleibt wo es ist. `UsageWrite` tauscht seine sechs Identitätsfelder gegen das
   Objekt.
2. Signatur an `AiModelProvider` / `AbstractChatProvider` / `AiModelService` (4 Überladungen); die fünf
   Aufrufstellen füllen sie; `AiChatOptions.tenantId/projectId` entfernen.
3. `UsageSink` + `UsageMeasurement` + Impl; vierter Ctor-Parameter in den sechs Providern.
4. `UsageAccountingChatModel` / `…StreamingChatModel`; Stapelung in `StandardAiChat`.
5. `kind`/`outcome`/`attempt`/`expiresAt` an `LlmUsageDocument` (+ `usage_ttl_idx`);
   `LlmUsageService.build` zieht Cache-Kosten jetzt aus echten Zahlen.
6. **Tagesbilanz**: `LlmUsageDailyDocument` + deterministische `bucketId` + `upsert`/`$inc` im selben
   `LlmUsageService.record`-Aufruf wie die Detailzeile (eine Methode, zwei Writes — nicht zwei
   Aufrufer). E11000-Retry-once. `usage_daily_ttl_idx`.
7. Retention beider Ebenen aus der Kaskade (§7); `expiresAt` der Tagesbilanz aus dem **Tag**, per
   `setOnInsert`.
8. `LlmCallTracker.persistUsage` und `LightLlmServiceImpl.persistUsage` löschen.
9. Report auf die Tagesbilanz umstellen — alle fünf Endpunkte als Projektion desselben Schlüssels,
   `by-engine` → `by-caller`; `detailHorizon` im DTO + Hinweiszeile in `UsageCostTab.vue`.
10. Tests: Decorator gegen Fake-Sink (Erfolg / Provider-Fehler / Cache-Tokens / zwei Versuche / zwei
    Chain-Einträge); Bucket-Schlüssel deterministisch; zwei nebenläufige `$inc` auf denselben Bucket
    summieren korrekt (Testcontainer); Retention tri-state Detail / bi-state Tagesbilanz als reiner
    Build-Test. `LlmCallTrackerUsageTest` und der Usage-Teil von `LightLlmServiceImplTest` wandern mit.

**Phase 2 — Embeddings und Bilder** in denselben Ledger (`kind`), Insights zeigt beides.

## 11. Risiken

- **Doppelzählung während der Migration.** Schritt 8 muss im selben PR liegen wie Schritt 4. Nicht
  aufteilen.
- **Die Tagesbilanz ist ab jetzt die Abrechnung — ein Fehler darin ist nicht reparierbar**, weil die
  Detailzeilen, aus denen man sie nachrechnen könnte, nach 60 Tagen weg sind. Deshalb der
  Nebenläufigkeits-Test gegen einen echten Mongo, nicht gegen Mockito. Und deshalb Detail-Retention
  großzügiger starten (60/14) und erst senken, wenn die Zahlen ein paar Wochen plausibel waren.
- **Zwei Mongo-Ops pro Call statt einer** (Insert + Upsert), jetzt auch im Fehlerpfad. Gegenüber einem
  LLM-Roundtrip Rauschen. Falls es je stört: die **Detailzeile** batchen, nie die Tagesbilanz — die ist
  das Geld.
- **UTC-Tag ist unumkehrbar** für Historie jenseits des Detailfensters. Bewusst entschieden (§6), aber
  wer später lokale Abrechnungstage braucht, muss das früh sagen.
- **Sechs Provider-Konstruktoren anfassen** ist mechanisch, aber breit. Kein zweites Thema in denselben
  Commit.

## 12. Euro-Korrektheit ist das Abnahmekriterium

**Regel:** wie auch immer gezählt wird — der Verbrauch muss stimmen, und vor allem der Betrag. Daraus
folgt die Antwort auf die Bild-Frage und drei harte Anforderungen an alles andere.

### Bilder: eine Autorität für Geld

`ImageCallRecord` trägt bereits `costUsd`, `qualityTier`, `outcome` und `durationMs` (`:60-77`) — die
Bilddaten sind vollständig und bepreist, es fehlt nur der Leser. Trotzdem **nicht** den Report zwei
Quellen lesen lassen:

- Der Ledger ist die **einzige** Stelle, aus der ein Betrag entsteht. Bild-Calls schreiben dorthin eine
  Zeile mit `kind=image`, gespeist aus `costUsd`.
- `image_call_records` bleibt **reiner Quota-Zähler** und wird nie in einen Betrag summiert. Es zählt
  bewusst auch `OUTCOME_PENDING`-Reservierungen (`ImageCallTracker:51`) — Reservierungen sind keine
  Kosten. Genau deshalb dürfen die beiden nie addiert werden.
- Die Ledger-Zeile entsteht erst beim **abgeschlossenen** Call, nicht bei der Reservierung.
- `ImageModelInfo` hat **keine Währung** — `costFor()` ist laut Doku USD. Die Ledger-Zeile schreibt
  `currency=USD`; die Annahme steht damit im Datensatz statt im Kopf. Bekommt ein Bildanbieter je eine
  andere Währung, ist `costPerImage` der Ort, an dem sie hinzukommt.

### Der Fund, der die Regel dringend macht

**33 von 72 gebündelten Chat-Modellen haben keinen `pricing:`-Block** — darunter `claude-opus-4` und
`claude-haiku-4-5`, während `claude-sonnet-4-5` einen vollständigen trägt (inkl. Cache-Raten). Heute
landen diese Calls als Token-only-Zeilen mit `costTotal=0` und `currency=null`, und `$sum: "$costTotal"`
summiert sie stumm als Null in eine Zahl, die aussieht wie ein Gesamtbetrag. Das ist exakt „die Euros
passen nicht", und es ist ein **Daten**problem — aber der Code muss es sichtbar machen, statt es zu
glätten.

### Drei Anforderungen, die daraus folgen

1. **Abdeckung ausweisen, nicht schätzen.** Der Tages-Bucket trägt `unpricedCalls` und
   `unpricedTokensIn/Out`. Der Report sagt „der Betrag deckt 94 % der Aufrufe" statt eine Summe zu
   zeigen, die vollständig aussieht. Eine unvollständige Zahl mit Fußnote ist brauchbar; eine ohne ist
   schlimmer als keine.
2. **„Kein Preis" von „kostet nichts" trennen.** Ein lokales Ollama-Modell kostet wirklich null; bei
   `claude-opus-4` fehlt der Eintrag. Am fehlenden Block sind die beiden nicht unterscheidbar. Auflösung
   im Katalog, nicht im Code: lokale Modelle bekommen einen **expliziten** Nullpreis
   (`pricing: {currency: …, inputPerMTok: 0, outputPerMTok: 0}`), danach heißt „kein Block" eindeutig
   „Preis fehlt" und `unpricedCalls` ist eine Arbeitsliste statt eines Rauschens. Fehlende Preise für
   bekannte Modelle nachpflegen ist Teil dieses PR, nicht danach.
3. **Genau ein Accounting-Decorator pro Draht-Call.** Doppelte Verschachtelung erzeugt keine sichtbare
   Störung, sondern eine glaubwürdige, doppelte Zahl — der gefährlichste Fehlermodus hier. Invariante,
   plus Test für den `ChainedAiChat`-Fall, wo mehrere `StandardAiChat` unter einem
   `ResilientChatModel` hängen.

Cache-Raten sind da, wo Preise da sind: 21 der 39 Blöcke tragen `cacheReadPerMTok`. Fehlen sie, werden
Cache-Token gezählt und mit 0 bepreist — bei Anthropic-Caching der größte Einzelposten. Gehört auf
dieselbe Katalog-Arbeitsliste wie Punkt 2.

### Abnahme vor „fertig"

Ein Tag Report-Summe gegen die Detailzeilen desselben Tages nachrechnen. Das ist die einzige Prüfung, die
die Verdichtung überhaupt verifizieren kann — und sie geht nur innerhalb des Detailfensters. Deshalb wird
sie einmal beim Bauen gemacht und als Test gegen einen Testcontainer festgeschrieben, nicht später
nachgeholt, wenn die Detailzeilen weg sind.
