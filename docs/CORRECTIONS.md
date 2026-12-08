# Matriz de correcciones aplicadas

## A1 — brechas de auditoría y arquitectura

1. **Orquestador real.** `SessionExecutionCoordinator` queda por encima de `AgentLoop`,
   serializa mediante `Mutex` por sesión y usa un puerto durable `SessionWorkStore`.
2. **Compactación y runTools.** `compact()` pertenece a `core-model`;
   `ToolRuntime.runTools()` está en `core-tools`.
3. **Permisos.** Se añade `MANAGED_ADMIN`. Las políticas `ALLOW_SESSION`,
   `ALLOW_PROJECT`, `DENY_ALWAYS` y `REQUIRE_BIOMETRIC` se documentan como extensiones
   propias, no como API de OpenCode.
4. **MCP/WebSocket.** No se afirma haber replicado OpenCode ni se incluye una implementación
   MCP incompleta. Queda como fase posterior.
5. **TOCTOU/DNS/errores.** Se añaden `PinnedPublicDns`, redirects desactivados,
   `PathGuard`, `AtomicFileCommit` y `SafeErrorSanitizer`.
6. **Grafo Gradle.** `core-agent` no depende de `core-memory`. La bóveda sí compila contra
   los tres puertos indicados en las instrucciones.
7. **Vertical.** AuthorizationGate + WriteService + EditService y pruebas reales en JVM.

## B2 — defectos residuales

- Se incluye `kotlinx-coroutines-test:1.9.0`.
- El comparador aplica `deny > exacta > literal más largo > reciente > alcance`.
- Los comodines se construyen carácter a carácter; no se depende de reemplazar `\*` dentro
  de `Regex.escape`, lo que habría convertido algunos patrones en literales.
- Se usa `SecureDirectoryStream` cuando el proveedor lo soporta y rename atómico como fallback.
- EditService documenta la lectura local posterior a `fs:write` y no devuelve el contenido
  leído en errores. Además detecta cambios de contenido antes del rename.

## B3/B4 — defectos latentes

- `SecureDirectoryStream<*>` y cast suprimido de forma explícita.
- `target.parent ?: return ...` en EditService.
- Para evitar el genérico recortado en los TXT, la deserialización utiliza el serializador
  explícito `MapSerializer`, sintaxis equivalente y sin HTML ambiguo.

## Correcciones adicionales detectadas durante la implementación

- El hash de la solicitud debe corresponder a sus recursos canónicos.
- El token expira en `now >= expiresAtMs`.
- La revisión se vuelve a evaluar tras persistir una decisión; así una aprobación guardada no
  invalida su propio token. Si la política cambia durante una autorización sin diálogo, se
  falla cerrado y se exige repetirla.
- La ruta de escritura debe ser relativa, no vacía y permanecer dentro de projectRoot.
- Se bloquean también IPv6 ULA y CGNAT, además de loopback, RFC1918 y link-local.
- Los archivos temporales usan `CREATE_NEW` y se limpian en `finally`.

## Actualización AgentLoop + MCP

- Se incorpora AgentLoop con límite de pasos, compactación al 75 %, usage, cancelación y
  separación de llamadas locales/providerExecuted.
- SessionExecutionCoordinator drena inputs mediante SessionMemoryPort y registra el Job antes
  de iniciarlo para evitar carreras de finalización.
- Se añaden STDIO, HTTP+SSE y WebSocket propio de Nanotec, correlación JSON-RPC y dos reintentos.
- MCP reutiliza PinnedPublicDns y liga cada invocación a action, argumentos y token de un solo uso.
- Los tests usan transportes/modelos falsos; no realizan tráfico de red externo.

## Actualización ToolRegistry + herramientas core

- ToolRegistry canonicaliza, solicita token y audita cada ejecución; los servicios consumen el
  token antes de leer/escribir/ejecutar.
- Se añaden seis herramientas de archivo, shell, cuatro Git, web_fetch/web_search, mcp_call y
  quince capacidades device_*.
- web_fetch exige una autorización nueva para cada redirect y no acepta credenciales en URL.
- El registro excluye providerExecuted del despacho local y mantiene concurrencia acotada.

## Pruebas

La suite cubre escritura/edición/backup, replay de token, revocación externa, persistencia de
sesión, deny administrativo/global, comodines, hash incoherente, expiración, symlinks, DNS y
redacción de credenciales.
