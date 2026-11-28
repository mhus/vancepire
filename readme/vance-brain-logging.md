# vance-brain — Datei-Logging

## Verhalten

Der Brain-Prozess schreibt parallel auf:

- **stdout** — Spring-Boot-Default-Pattern (gefärbt, nützlich beim `mvn spring-boot:run`).
- **Datei** `vance-brain.log` — gleiche Datei bei jedem Start, **append=false**,
  d.h. wird beim Start überschrieben. Gedacht fürs Dev-Debugging: nach einem
  Lauf `tail -f vance-brain.log` oder in Editor öffnen, ohne durch Historie zu
  scrollen.

Der Pfad ist relativ zum Working-Directory. Bei `mvn spring-boot:run` ist das
das `vance-brain/`-Modul, d.h. die Log-Datei landet unter
`vance/vance-brain/vance-brain.log`.

## Umsetzung

- `src/main/resources/logback-spring.xml` — ersetzt Spring Boots Default-
  Logback-Config. Includet das Standard-`console-appender.xml` (damit der
  Konsolen-Output identisch zu anderen Boot-Modulen bleibt) und definiert
  einen eigenen `FileAppender` mit `<append>false</append>`.
- `application.yml` — `logging.file.name: vance-brain.log` wird via
  `<springProperty>` in die Logback-Config hineingereicht.

Kein `RollingFileAppender`, keine Rotation — eine Datei pro Lauf genügt im
Dev-Workflow.

## Ändern

**Anderen Pfad:**
```yaml
logging:
  file:
    name: /var/log/vance/brain.log
```

**Zusätzliches Log-Level pro Paket:**
```yaml
logging:
  level:
    de.mhus.vance.brain.ai: DEBUG
```

**Append statt Overwrite:** `<append>true</append>` in `logback-spring.xml`
setzen und Rolling-Policy ergänzen, falls Rotation gewünscht.
