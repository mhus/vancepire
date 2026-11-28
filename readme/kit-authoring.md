# Kit-Authoring — Kits im Projekt entwickeln (Creator)

> Wie der Creator ein Projekt zur Kit-Quelle macht, den Zustand validiert
> und den Kit exportiert. Konzept und alle Regeln:
> [`specification/public/kits.md`](../specification/public/kits.md) §4.3/§6.6.
> Die Tools sind **Creator-exklusiv** — kein anderes Recipe führt sie, die
> Default-Chats exkludieren die Familie (`_destructive_excludes` in
> arthur/discuss/eddie), das Manual liegt nur im Creator-Manual-Pfad
> (`_vance/creator/manuals/kit-authoring.md`).

## Was gebaut ist

| Stück | Wo |
|---|---|
| `KitAuthoringRequestDto` / `KitAuthoringValidationDto` | `vance-api/.../kit/` (TS-generiert) |
| `KitAuthoringValidator` (Pre-Flight-Check) | `vance-brain/.../kit/KitAuthoringValidator.java` |
| `KitService.createAuthoringManifest` / `validateAuthoring` | `vance-brain/.../kit/KitService.java` |
| Strict-Lade (fehlerhaft ≠ nicht vorhanden) | `KitRecordStore.loadManifestStrict` / `loadDescriptorStrict` (`ManifestLoad`/`DescriptorLoad`) |
| Tools `kit_promote`, `kit_source_create`, `kit_source_validate` | `vance-brain/.../tools/kit/` (Label `kit-authoring`, deferred) |
| Recipe-Wiring | `creator.yaml` (`@kit-authoring`, `kit_export`, `kit_status` + Manual-Hook) |
| Manual | `_vance/creator/manuals/kit-authoring.md` |
| Unit-Tests | `KitAuthoringValidatorTest` (11), `KitServiceTest` (+10) |

## Die drei Wege zum Authoring-Manifest

`_vance/kits/manifest.yaml` („dieses Projekt *ist* der Kit") entsteht auf
drei Wegen:

1. **`writeManifest` beim Install** — REST/UI-Parameter, bewusst *nicht*
   auf dem `kit_install`-Tool exponiert.
2. **Promote** — aus einem Install-Record: `kit_promote` (Tool, REST
   `POST …/promote/{kitId}`, UI-Checkbox). Danach schreibt jedes Update
   dieses Kits das Manifest mit.
3. **From Scratch** — `kit_source_create`: für ein Kit, das nirgends
   installiert war. Der Autor schreibt den Kit-Inhalt als normale
   Projektdokumente/Settings, das Tool deklariert per Namensliste, was
   zum Kit gehört.

## Wichtige Invarianten (und warum)

- **`origin_url` ist Pflicht beim From-Scratch-Create.** `parseManifest`
  verlangt ein Origin mit URL — ohne würde das Manifest beim nächsten
  Lesen als „nicht vorhanden" gelten und das Projekt wäre Quelle und
  Nicht-Quelle zugleich.
- **Gelistete Artefakte müssen existieren.** Der `KitTreeWriter` lässt
  fehlende stillschweigend weg — der Create verweigert deshalb vorher,
  der Validator meldet es als Fehler.
- **`hasEncryptedSecrets` berechnet der Server** aus den echten
  Setting-Typen. Das Flag ist das einzige Vault-Signal beim Export — ein
  falsches hieße Passwort-Abfrage ohne Grund oder stillen Verlust von
  Credentials.
- **Descriptor (`_vance/kits/kit.yaml`) wird mitgeschrieben.** Ohne ihn
  degeneriert der Export zum generierten Minimum und verlöre
  `sealed`/`installable`/`policy`/`vendor`/….
- **Ein Projekt = eine Kit-Quelle.** Create und Promote verweigern,
  wenn schon ein Manifest existiert.

## Validate vor Export

`kit_source_validate` (READ-gegate, schreibt nichts) prüft: Manifest
parst (mit konkreter Fehlermeldung statt still-absent), alle
Dokumente/Settings existieren, keine Kit-eigenen Pfade gelistet
(`_vance/kits/**`, `_vance/config/kit-*`), Secrets-Flag ehrlich,
Descriptor vorhanden + namenskonsistent, keine Duplikate. `valid=true`
heißt: Export macht, was das Manifest sagt.

## Typische Creator-Session

```
Nutzer: "mach aus diesem Projekt einen Kit, den wir anderswo installieren können"
  → manual_read('kit-authoring')
  → kit_status            (was ist installiert, ist das Projekt schon Quelle?)
  → kit_source_create     (name/description/origin_url + doc_list-erhobene Artefakte)
  → doc_edit             (_vance/kits/kit.yaml: vendor/license/policy nach Wunsch)
  → kit_source_validate  (Pre-Flight, Fehler fixen)
  → kit_export           (push; vault_password nur wenn hasEncryptedSecrets)
```

Alternativ von einem installierten Kit aus: `kit_promote` statt
`kit_source_create`.

## Nicht Teil des Features (bewusst)

- **Keine REST-Endpunkte** für Create/Validate — die Tools sind die
  Creator-Oberfläche; die Web-UI erreicht Promote über die bestehende
  Checkbox (`POST …/promote/{kitId}`).
- **Kein Demote** (Manifest wieder löschen) auf Tool-Oberfläche —
  `KitRecordStore.removeManifest` existiert, hat aber keinen Aufrufer;
  wer es wirklich braucht, macht das bewusst per Hand.
- **`kit_migrate_legacy`** bleibt REST/UI-exklusiv — Migration ist ein
  bewusst expliziter Schritt, kein Agent-Weg.
