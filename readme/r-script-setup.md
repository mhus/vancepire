# r_script — Local Setup (macOS)

Lives in the `vance-addon-brain-rlang` addon. The R interpreter and
the `Rserve` R-package must be present on the host; the addon spawns
the `R CMD Rserve` daemon **lazily on the first tool call** — you do
not start it by hand anymore.

## One-time install

```bash
# R interpreter via brew
brew install --cask r          # full R + R.app, recommended
# or:
# brew install r               # CLI only, no R.app

# Rserve + recommended packages (tidyverse, forecast)
R --no-save <<'EOF'
install.packages(c("Rserve", "tidyverse", "forecast", "data.table"),
                 repos = "https://cran.r-project.org")
EOF
```

The `install.packages` line takes a few minutes the first time
(tidyverse pulls in dozens of dependencies). After that the
packages live in your user library and persist across upgrades.

## How the daemon comes up

The first time the LLM calls `r_script`, `RserveDaemonManager`
spawns `R CMD Rserve --no-save --RS-conf /dev/null --RS-port 6311`
as a child process of the Brain JVM, polls the port until it
answers (up to `vance.rserve.startupTimeoutSec`, default 10s), and
caches the handle. Subsequent calls reuse it; the daemon is killed
on Brain shutdown via `@PreDestroy`.

Brain-log lines you should see on first use:

```
Starting Rserve daemon on port 6311…
[rserve] Rserve started in daemon mode
Rserve daemon ready on port 6311
```

If R isn't on PATH or the Rserve R-package is missing, the tool
throws `ToolException` with a pointed install hint instead of
silently failing.

## Configuration

In `application-local.yaml`:

```yaml
vance:
  rserve:
    enabled: true               # set false to disable the r_script tool entirely
    host: 127.0.0.1
    port: 6311
    autostart: true             # set false if you manage Rserve externally (systemd, launchd, …)
    startupTimeoutSec: 10
```

`autostart` is forced off automatically when `host` is non-loopback
— the addon will not try to start a remote daemon.

## Manual Rserve management (optional)

If you want to keep an Rserve running yourself (for example as a
`launchd` service so the first call is faster), set
`vance.rserve.autostart=false` and start it the classic way:

```bash
nohup R -e 'Rserve::Rserve(args="--no-save")' > /tmp/rserve.log 2>&1 &
nc -z 127.0.0.1 6311 && echo "Rserve up" || echo "Rserve down"
```

## Performance expectations

| Workload | Wall-clock |
|---|---|
| Daemon cold-start (first call ever) | ~1–3 s once |
| `mean(1:1e6)`, `sd(...)` | ~10 ms |
| `lm(mpg ~ wt + hp, data=mtcars)` + `summary` | ~50 ms |
| Time-series `auto.arima` on 144 obs (AirPassengers) | ~500 ms |
| `library(tidyverse)` first time per Rserve session | ~2 s |
| ggsave a 600×400 PNG | ~200 ms |

Library-load cost is paid once per daemon lifetime (Rserve keeps
the namespace warm across calls), so a chat session with 5
sequential R calls only pays `library(tidyverse)` once.

## What about Docker?

The Brain Dockerfile installs `r-base`, `r-cran-tidyverse`,
`r-cran-forecast`, `r-cran-data.table`, and the `Rserve` package.
The container entrypoint no longer starts the daemon — the addon
spawns it on first tool call, identical to local.

See `deployment/docker/brain/Dockerfile`.

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `Cannot start Rserve: R is not on PATH` | R not installed | `brew install --cask r` |
| `Rserve startup failed (process exited with N)` | Rserve R-package missing or port collision | `R -e 'install.packages("Rserve")'`; check `lsof -i :6311` |
| `Rserve did not become reachable in 10s` | Slow first start or wrong port | Bump `vance.rserve.startupTimeoutSec`; verify `port` matches |
| `Could not open Rserve connection` mid-call | Daemon died between calls | Next call respawns automatically — usually transparent |
| "package 'X' is not available" | Not in user library | The LLM can install via `r_script(script="install.packages('X', repos='https://cran.r-project.org')")` — persists across the daemon lifetime |
