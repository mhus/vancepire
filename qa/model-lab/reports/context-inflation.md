# Context-Inflation — Laborlauf

Endpoint: http://localhost:11434, num_ctx=131072

## Ablation — kumulativer Aufbau eines echten Arthur-Turns

| Schritt | Zeichen | muse-glimmer:30b-mlx | gemma4:31b-mlx | qwen3.6:35b |
|---|---:|---:|---:|---:|
| leer | 45 | 42 (0.93) | 31 (0.69) | 31 (0.69) | 
| +system-prompt | 52,352 | 13,051 (0.25) | 14,100 (0.27) | 13,694 (0.26) | 
| +286 tools | 183,672 | 86,699 (0.47) | 44,931 (0.24) | 48,408 (0.26) | 
| +6 text-turns | 184,920 | 87,011 (0.47) | 45,244 (0.24) | 48,721 (0.26) | 
| +12 tool-runden | 235,204 | 101,471 (0.43) | 60,452 (0.26) | 63,257 (0.27) | 

## Grenzkosten je Komponente (Tokens pro zusätzlichem Zeichen)

| Komponente | muse-glimmer:30b-mlx | gemma4:31b-mlx | qwen3.6:35b |
|---|---:|---:|---:|
| +system-prompt | 13,009 / 52,307 = 0.25 | 14,069 / 52,307 = 0.27 | 13,663 / 52,307 = 0.26 | 
| +286 tools | 73,648 / 131,320 = 0.56 | 30,831 / 131,320 = 0.23 | 34,714 / 131,320 = 0.26 | 
| +6 text-turns | 312 / 1,248 = 0.25 | 313 / 1,248 = 0.25 | 313 / 1,248 = 0.25 | 
| +12 tool-runden | 14,460 / 50,284 = 0.29 | 15,208 / 50,284 = 0.30 | 14,536 / 50,284 = 0.29 | 

## Skalierung — Tool-Runden mit 4K-Dokument je Ergebnis

| Tool-Runden | Zeichen | muse-glimmer:30b-mlx | gemma4:31b-mlx | qwen3.6:35b |
|---:|---:|---:|---:|---:|
| 0 | 184,920 | 87,011 (0.47) | 45,244 (0.24) | 48,721 (0.26) | 
| 3 | 197,490 | 90,626 (0.46) | 49,045 (0.25) | 52,354 (0.27) | 
| 6 | 210,060 | 94,241 (0.45) | 52,846 (0.25) | 55,987 (0.27) | 
| 12 | 235,204 | 101,471 (0.43) | 60,452 (0.26) | 63,257 (0.27) | 
| 24 | 285,508 | 115,931 (0.41) | 75,680 (0.27) | 77,813 (0.27) | 
