# Modo abierto (comportamiento tipo OpenCode)

`OPEN_MODE = true` en `NanotecApplication.kt` (ponlo en `false` para volver al modo confinado).

| Antes | Ahora |
|---|---|
| `maxSteps = 20` → "Límite máximo de pasos alcanzado" | Sin tope de pasos (`Int.MAX_VALUE`); solo termina cuando el modelo deja de pedir herramientas o lo cancelas |
| Rutas relativas, sin `..`, sin symlinks | Rutas absolutas y relativas, `..` y symlinks permitidos (`AccessPolicy.openAccess`) |
| `shell:exec`, `mcp:call`, `device:*`, `skill:install` pedían aprobación | Permitidos por defecto; `fallback = ALLOW` para cualquier otra acción |
| Shell exigía biometría en cada comando | Sin biometría |
| Shell: timeout 30 s (máx. 120 s), entorno vacío | Timeout 2 min por defecto (máx. 1 h), hereda el entorno del proceso |
| Herramientas en paralelo: 4 | 16 |
| Barra de contexto = suma de todos los pasos (pasaba de 1M con ~60k reales) | Barra de contexto = uso real del último paso |
| Compactación al 75 % solo por estimación caracteres/4 | Usa el mayor entre la estimación y el uso real reportado por el proveedor |

Siguen mandando las reglas **DENY** que guardes tú en Políticas. El resto de límites de lectura
(2000 líneas, 50 KB por lectura, 500 entradas en list_dir, 200 en glob) coinciden con los de
OpenCode y no se tocaron. Android sigue aplicando sus propios permisos al proceso.

No compilado ni probado en dispositivo (sin Android SDK en este entorno): ejecuta
`./gradlew :core-security:test :core-agent:test :core-tools:test :app:assembleDebug`.

## Desborde de contexto (HTTP 400 "maximum context length")

Causa real: `CompactCapableModelClient` no lo implementaba ningún cliente, así que la compactación
nunca se ejecutaba y el historial completo (incluidas todas las salidas de herramientas) se reenviaba
en cada paso hasta superar la ventana del modelo.

- **Poda de salidas antiguas** (como OpenCode): solo las salidas de herramientas más recientes
  (~40k tokens) van completas al modelo; las anteriores se sustituyen por un marcador. No borra nada
  de la base de datos. Ninguna salida individual pasa de 60 000 caracteres.
- **Compactación real**: al llegar a min(70 % de la ventana, 300k tokens) el modelo resume el
  historial antiguo por streaming y la conversación continúa; no se detiene la tarea.
- **Reintento ante desborde**: si el proveedor devuelve context_length, compacta a la fuerza y
  reintenta el paso (hasta 3 veces).
