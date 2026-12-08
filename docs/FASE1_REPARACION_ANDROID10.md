# Fase 1 — Reparación técnica y compatibilidad Android 10 (API 29)

> **Estado honesto.** Esta fase se hizo en un entorno sin Gradle, sin SDK de Android y sin emulador.
> Todo lo marcado VERIFICADO se comprobó por inspección o por un escáner estático ejecutado aquí;
> los tests están escritos pero **no se ejecutaron**. La validación real queda automatizada en CI
> (job `android29` + tests JVM) y debe confirmarse en el SM-A516U. No se afirma compatibilidad con
> Android 10 hasta que ese job y la prueba en el dispositivo pasen.

## 1. Causa raíz
**NA-001.** Java 11 añadió `Files.readString`, `Files.writeString` y `Path.of`. Se compila con
Java 17 (resuelven en el compilador), pero el runtime de Android 10 (API 29) no los trae: fallan en
ejecución con `NoSuchMethodError`. El desugaring no cubre estas APIs de NIO. Las tres ubicaciones
del informe eran reales; las de `FileTools.kt` (líneas 162/179/180) eran código añadido por mí en la
v0.4 (`edit_file`) sin comprobar el nivel de API.

**NA-002.** `IdempotencyLedger` usaba `Path.of(System.getProperty("user.home"), …)` (`user.home` es
null en Android hasta que la app lo fija) y ocultaba/copiaba archivos corruptos sin informar;
`McpManager.persist()` envolvía `file.writeText` en `runCatching`, así que una escritura fallida se
daba por buena, y `load()` devolvía lista vacía ante cualquier error (se podía **sobrescribir una
configuración válida** con una vacía tras un fallo de lectura). Además `add()` escribía el token y
la configuración sin manejar excepciones dentro de un `launch` sin handler: un fallo del vault
cerraba la app.

**NA-003.** Errores genéricos sin causa (`unexpectedFileFailure()` perdía la excepción original) y
fallos de persistencia tragados con `runCatching`.

## 2. Inventario de APIs incompatibles (NA-004)
Se auditó todo `src/main` de todos los módulos con las expresiones: `Files.readString`,
`Files.writeString`, `Path.of(`, `Files.mismatch`, `InputStream.readAllBytes()`, `readNBytes`,
`transferTo`, `List/Set/Map.of`, `Map.entry`, `Stream.toList()`, `String.strip*`, `Optional.isEmpty`,
`HexFormat`.

| Archivo (v0.5) | Línea | API | Estado |
|---|---|---|---|
| core-security/…/FileServices.kt | 136, 147, 155 | `readString` / `writeString` / `readString` | Corregido |
| core-tools/…/FileTools.kt | 162, 179, 180 | idem | Corregido |
| core-mcp/…/IdempotencyLedger.kt | 128, 185, 218 | `readString` / `writeString` / `Path.of` | Corregido |

No hay más ocurrencias. Otras APIs NIO usadas (`Files.move/ATOMIC_MOVE`, `Files.list`,
`newDirectoryStream`, `Paths.get`, `Files.copy`) existen desde API 26.
**Dependencias:** JGit 5.13.3 (git sin binario) es Java puro con compatibilidad Android conocida pero
**no verificada en este dispositivo** (ver pendientes). El resto de dependencias no se auditó a nivel
de bytecode (requiere el APK compilado y `D8/lint`).
**Regresión:** `ForbiddenApiScanTest` (core-security) falla si alguna de esas APIs reaparece en
cualquier módulo.

## 3. Cambios y sustituciones
Nuevo `core-security/…/NioCompat.kt`:
- `readUtf8(path, maxBytes)` = `Files.readAllBytes` + decodificación **UTF-8 estricta**
  (`CodingErrorAction.REPORT`). Se evita `String(bytes, UTF_8)` a propósito: sustituiría bytes
  inválidos por U+FFFD y un `edit_file` sobre un archivo Latin-1 lo reescribiría corrupto, mientras
  que `Files.readString` lanzaba excepción. Conserva esa semántica. Comprueba el tamaño **antes** de leer.
- `writeUtf8(path, text, vararg options)` = `Files.write(path, bytes UTF-8, *options)`; sin opciones
  usa CREATE/TRUNCATE_EXISTING/WRITE igual que `writeString`.
- `pathOf(...)` = `Paths.get(...)`.

| Archivo | Líneas actuales | Cambio |
|---|---|---|
| FileServices.kt (`EditService`) | 139, 150, 152 | `NioCompat`; límite de 5 MiB al editar (antes sin límite en lectura); la causa técnica se conserva en `cause`; mensajes seguros para UTF-8 inválido / no existe / sin permiso / demasiado grande |
| FileTools.kt (`edit_file`, `write_file`) | 183, 201, 202 | `NioCompat`; límite 5 MiB; respaldo previo vía `FileBackups` |
| IdempotencyLedger.kt | 147, 203, 239 | `NioCompat`; ver §5 |
| SafeErrorSanitizer.kt | — | `unexpectedFileFailure(cause)` y `knownFileFailure()` |

**Seguridad conservada (§4 del spec):** `PathGuard`/`CorePathGuard`, comprobación de enlaces
simbólicos, autorización, límites de tamaño, comprobación de modificación concurrente (se vuelve a
leer el destino antes del commit), temporales en el mismo directorio y limpieza en `finally`, y
reemplazo atómico no se tocaron.
**Copias de respaldo:** `WriteService`/`EditService` mantienen su `.nanotec.bak`. En las herramientas
`write_file`/`edit_file` los respaldos se habían eliminado en la v0.4 (ensuciaban el repositorio del
usuario); ahora se **restauran fuera del proyecto**: `ToolContext.backupDir` = `filesDir/backups`, con
los últimos 100 por nombre. Si el respaldo falla, la operación se aborta (fail-closed).

## 4. Persistencia MCP (NA-002)
- `McpServerStore` (nuevo): `load()` distingue `Missing` / `Loaded` / `Corrupt` / `ReadError`;
  `save()` escribe un temporal en el mismo directorio y reemplaza (atómico si hay soporte), con permisos de
  propietario y **lanza** `IOException` si falla.
- Archivo corrupto → se aparta como `mcp_servers.json.corrupt-<ms>` y se informa (no se pierde).
  `ReadError` → no se permite guardar hasta poder leer (no se pisa un archivo válido).
- `McpManager`: la carga ya no ocurre en el hilo principal; `add/remove/setEnabled` guardan **antes**
  de aplicar el cambio y lo **revierten** (incluido el token recién escrito) si falla; errores
  comprensibles en `error` (se muestran en pantalla); los fallos del vault ya no cierran la app.
  Los tokens siguen únicamente en `SecretVault` (el JSON no contiene `token`/`Authorization`: lo
  comprueba `McpServerStoreTest`).
- `IdempotencyLedger`: `loadWarning` expone el aviso de archivo dañado (archivo apartado con marca de
  tiempo); un error de lectura se propaga sin descartar el registro; si **no se puede persistir** una
  reserva, se revierte la entrada en memoria y se lanza un error claro (sin entradas fantasma);
  permisos 0600 con alternativa por API `File` si POSIX no está soportado; `defaultStoragePath` ya no
  falla con `user.home` nulo. TTL/LRU y semántica de estados sin cambios.
- No se cambió el protocolo ni la configuración de servidores.

## 5. Manejo de excepciones (NA-003)
- Estados distintos en el chat/agente: iniciada (`LocalToolDispatched`) → ejecutada/completada o
  fallida (`LocalToolCompleted(success, result)`); `mcp_call` y las herramientas `servidor_herramienta`
  tratan `isError:true` del servidor como **fallo** (antes devolvían el JSON como éxito).
- Quitados los `runCatching` que ocultaban fallos de persistencia (`McpManager`, auto-aprobación).
  Quedan `runCatching` deliberados y acotados: limpieza de temporales, cierre de sesión MCP,
  nombre/título cosmético, permisos.
- Los mensajes al usuario no exponen rutas ni tokens; la causa técnica se conserva en `cause`.
- Nota: `shell` devuelve `exit_code` distinto de 0 como resultado (no como excepción), igual que OpenCode.
  `decodeToolCalls` (Room) todavía descarta en silencio llamadas con JSON dañado al reconstruir historial.

## 6. Pruebas
Nuevas (escritas, **no ejecutadas aquí**):
- `NioCompatTest` — UTF-8, UTF-8 inválido, CREATE_NEW, límite de tamaño, `pathOf`.
- `ForbiddenApiScanTest` — NA-004 (la misma búsqueda se simuló aquí con 0 coincidencias).
- `FileToolsCompatTest` — escritura/lectura UTF-8, archivo grande (4.9 MB) y rechazo >5 MiB, edición
  única / `replace_all` / ambigua, CRLF preservado, archivo no UTF-8 intacto, límite al editar,
  traversal y ruta absoluta, enlaces simbólicos, sin temporales, respaldos fuera del proyecto.
- `IdempotencyLedgerPersistenceTest` — reinicio, archivo corrupto, error de lectura, fallo al persistir
  sin entrada fantasma, sin temporales.
- `McpServerStoreTest` — vacío, ida y vuelta, sin tokens en disco, corrupto, fallo de guardado.
- `McpProxyToolTest` — nombre válido, esquema, `isError`.
- `Api29CompatInstrumentedTest` — las mismas rutas ejecutadas en el runtime real de Android.

**No cubierto por tests:** detección de modificación concurrente (requiere inyectar una escritura entre
el temporal y el commit; el código se conservó sin cambios), y la recuperación de conexión MCP real.

## 7. Resultados
| Entregable | Estado |
|---|---|
| Causa raíz de cada error | VERIFICADO (análisis de código) |
| Inventario de APIs incompatibles | VERIFICADO (escaneo estático de `src/main`) |
| Archivos y líneas modificados | VERIFICADO |
| Sustituciones y semántica | VERIFICADO por inspección; sin ejecutar |
| Cambios de persistencia MCP | VERIFICADO por inspección; sin ejecutar |
| Tests nuevos | PARCIAL: escritos, sin ejecutar |
| Resultado de los tests existentes | PENDIENTE (CI) |
| Compilación del APK | PENDIENTE (CI) |
| SHA-256 del APK | PENDIENTE (el CI lo imprime y lo sube con el APK) |
| Pruebas en Android API 29 | PENDIENTE (job `android29` del CI + dispositivo) |
| Pruebas MCP reales (conexión, invocación, recuperación) | PENDIENTE |
| Compatibilidad con Android 10 | **No afirmada** |

## 8. Pendientes y riesgos
- Ejecutar CI y revisar fallos; la compilación de Compose/Kotlin no se pudo comprobar aquí.
- JGit en Android 10: validar `git_status/commit` en el dispositivo (posibles problemas con clases de
  `java.lang.management`). Hay alternativa al binario `git` del sistema.
- `applicationId`: el spec indica `com.nanotec.agent`; este código usa `com.nanotec.app`. No se cambió
  (cambiarlo impide actualizar sobre la instalación actual).
- Mi base es el zip v0.5; si tu repositorio tiene arreglos propios (p. ej. compilación), súbelo para fusionar.
