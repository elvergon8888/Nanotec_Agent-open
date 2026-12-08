# Nanotec Agent — análisis y correcciones (v0.2 → v0.4)

> Estas correcciones se hicieron por análisis estático del código. No se pudo ejecutar Gradle en
> el entorno de revisión: compila el proyecto con GitHub Actions (o `./gradlew :app:assembleDebug`)
> y revisa los errores antes de dar por buena la entrega.

## 1. "No se instaló la app"
Causa principal: cada ejecución de GitHub Actions generaba un keystore *debug* nuevo, así que cada
APK salía con una firma distinta. Android rechaza actualizar una app sobre otra con firma diferente
y muestra el aviso genérico "No se instaló la app". Además `versionCode` era siempre 1.

- `app/nanotec-debug.keystore` estable, usado por `debug` y `release` (`.gitignore` ya no lo excluye).
- `versionCode` = número de ejecución de CI.
- Icono adaptativo y `android:theme` definidos; el manifiesto ya no depende del tema por defecto.
- El CI verifica la firma del APK (`apksigner`) y el paquete (`aapt`).
- **Primera instalación de esta versión:** desinstala la Nanotec anterior (otra firma) una sola vez.
  Desde ahí las actualizaciones se instalan encima sin perder datos.

## 2. Bugs que rompían la app en uso
- Chat: id fijo `a-stream` → crash de `LazyColumn` (clave duplicada) en el segundo mensaje.
- Chat: estado `FINISHED` tras el primer paso del agente (el botón Stop desaparecía a mitad de turno).
- Room: sin migración; ahora `fallbackToDestructiveMigration()` evita crash al actualizar el esquema.
- Shell: leía stdout/stderr después de `waitFor`, bloqueando comandos con salida > 64 KB.
- Navegación: 10 pestañas en `NavigationBar` → menú lateral.

## 3. Modelos y proveedores (la pantalla "Modelos" no hacía nada)
- `DynamicProviderRegistry`: el agente usa el modelo activo configurado en la app.
- API key por configuración (`apiKeyRef`), así puedes tener NVIDIA y OpenAI a la vez.
- Presets: NVIDIA NIM, OpenAI, OpenRouter, Anthropic, Gemini, Ollama. Se puede quitar un proveedor.
- Anthropic: URL corregida (`/v1/messages`), `tool_use` y `tool_result` bien formados.
- Gemini: herramientas (`functionDeclarations`, `functionCall`, `functionResponse`) y `systemInstruction`.
- Ollama: herramientas y argumentos como objeto.
- Errores HTTP con extracto del cuerpo (401/404/429 ya son diagnosticables); ids de tool call de respaldo.

## 4. Lo que faltaba
- Prompt de sistema (antes el modelo no sabía que tenía herramientas).
- `web_search` real (DuckDuckGo HTML) en lugar del stub vacío.
- Autoscroll y `imePadding` en el chat.

## 5. Pendientes de la v0.2 — ahora resueltos
- **Servicio en primer plano** (`AgentForegroundService`): se inicia al enviar un mensaje y se detiene al
  terminar el turno; notificación con botón "Detener", wake lock con tope de 2 h. Los ViewModels de chat,
  sesiones y proyecto viven en el contenedor, así que sobreviven a rotaciones. Si el agente pide una
  aprobación estando en segundo plano, queda esperando hasta que abras la app.
- **Carpeta de proyecto**: nueva pantalla *Proyecto* (selector de carpeta + permiso de acceso a archivos;
  Android 11+: "todos los archivos", Android 10: permiso de almacenamiento). La ruta se guarda en ajustes y
  el chat la muestra. Funciona con almacenamiento interno compartido y, en general, tarjeta SD.
- **Git sin binario**: `git_status/diff/log/commit` y nuevo `git_init` usan JGit (Java puro). Si JGit no
  cargara en un dispositivo, se intenta el `git` del sistema.
- **Markdown en el chat**: títulos, negritas, cursivas, código en línea, bloques de código con botón
  *Copiar*, listas, citas, tablas (monoespaciadas) y enlaces.
- **Historial persistente**: la lista de sesiones ahora vive en Room (con borrado real), las sesiones se
  titulan con el primer mensaje, se restaura la última sesión al abrir la app y su historial (incluidas
  tarjetas de herramientas) se recarga al reabrir.

## 6. Pendiente
- Verificar en un dispositivo real: JGit en Android (carga de clases), el permiso de todos los archivos y la
  notificación del servicio. Nada de esto se pudo ejecutar en el entorno de revisión.
- Clonar repos remotos (`git_clone`) y push/pull con credenciales.
- Enlaces clicables en Markdown y resaltado de sintaxis en los bloques de código.
- Notificación al terminar una tarea o al necesitar aprobación en segundo plano.
- Keystore propio por secreto de CI si se publica fuera de pruebas.

## 7. v0.4 — "Bloqueado por política", catálogo estilo OpenCode y agente real
Análisis hecho sobre el repo de OpenCode (`packages/core`: catálogo `models-dev`, prompts del sistema,
herramientas `read/edit/write/todowrite`, agente `plan`).

**Causa del "Bloqueado por política" / DENIED en todo:** la puerta de permisos deniega por defecto
cuando no hay reglas guardadas, y la app nunca sembró ninguna ("Reglas activas: 0"). Ni enviar un
mensaje ni guardar un proveedor podían autorizarse. Ahora `DefaultsRuleStore` aplica políticas por
defecto como OpenCode: acciones de la interfaz, lectura/escritura de archivos del proyecto, git,
web y todo → permitidas; `shell:exec`, `mcp:call`, `skill:install` y `device:*` → piden
confirmación; lo desconocido sigue denegado. Cualquier regla del usuario las supera. Además se quitó
la biometría obligatoria al guardar un proveedor.

**Proveedores y modelos como OpenCode:** la app trae el catálogo de OpenCode (322 proveedores,
8183 modelos con herramientas, generado con `tools/build_catalog.py`) y lo actualiza desde
models.dev. Pantalla *Modelos*: buscas un proveedor, pegas solo la API key y eliges modelo; URL,
protocolo y contexto salen del catálogo. Una clave por proveedor (cifrada). El formulario manual
quedó como "Proveedor personalizado".

**Agente:** prompt de sistema derivado del de OpenCode + contexto Android; lee `AGENTS.md`/`CLAUDE.md`
del proyecto; modo **Plan** (solo lectura) y **Build**; `todowrite`; `read_file` con líneas
numeradas, paginación y directorios; `edit_file` con coincidencia única, soporte CRLF y pista de
"líneas más cercanas"; ya no deja archivos `.nanotec.bak` en tu proyecto.

**Pendiente:** subagentes (`task`), herramienta `apply_patch`, preguntas interactivas (`question`),
instalación de MCP desde catálogo, resaltado de sintaxis, y probar todo en dispositivo.

## 8. v0.5 — MCP por URL, adjuntos y nueva interfaz
**Timeouts:** los modelos usan un cliente HTTP propio con lectura de hasta 5 min (antes 60 s, y 10 s
en Ollama); los errores de red ya no dicen solo "timeout".

**MCP (OpenCode MCP Bridge, Termux, cualquier servidor):** causas del fallo que el propio agente
reportó: (1) el cliente bloqueaba `127.0.0.1` (protección SSRF) y (2) solo hablaba el MCP antiguo por
SSE, no *Streamable HTTP* (`/mcp`), (3) acciones `mcp:connect:*` caían en la denegación por defecto y
(4) `mcp_call` exigía un servidor ya registrado, sin pantalla real para registrarlo (la lista no se
guardaba). Ahora: transporte `HTTP_STREAMABLE` (sesión `Mcp-Session-Id`, JSON o SSE), loopback permitido
siempre y LAN con casilla explícita, token Bearer cifrado, `McpManager` persistente que reconecta al
abrir y **descubre las herramientas (tools/list) para exponerlas al agente como `servidor_herramienta`**.
Casilla para aprobar sus herramientas automáticamente (si no, una confirmación por llamada).

**Adjuntos:** botón ＋ en el chat (foto/imagen y documento) y *Compartir con Nanotec* desde otras apps.
Imágenes reducidas y enviadas como multimodal a OpenAI-compatibles, Anthropic, Gemini y Ollama (solo
modelos con visión; el catálogo marca cuáles); PDF → primeras 5 páginas como imagen; texto, código,
JSON, CSV, MD y DOCX → su texto dentro del mensaje.

**Interfaz clonada de OpenCode:** paleta de OpenCode, mensajes del usuario con barra de acento y
respuestas a ancho completo con Markdown, herramientas como filas colapsables con estado,
panel de tareas (todowrite), caja de entrada con ＋ / Build-Plan / selector de modelo en hoja
inferior con búsqueda, y pantalla de bienvenida.

**Pendiente:** subagentes, `apply_patch`, preguntas interactivas, instalación de MCP desde catálogo,
autocompletado de rutas con @ y comandos /, cámara directa, y probar todo en dispositivo.

## 9. v0.6 — Fase 1 (Android 10) e interfaz nueva
Detalle completo y estado de verificación en `docs/FASE1_REPARACION_ANDROID10.md`.
**Interfaz** (sistema de diseño "Material 3 Dark Technical" de `Nanotec_Agent-interfaznueva.zip`): tema oscuro por defecto
con la paleta del diseño, tipografías Red Hat Text / Instrument Sans / Red Hat Mono, iconos Material
Symbols (ver `docs/THIRD_PARTY.md`), barra inferior de 4 destinos y las cuatro pantallas
(Chat con tarjeta AgentLoop y cronómetro del servicio en primer plano, Modelos y Proveedores con filtros,
claves enmascaradas y "Probar", MCP y Herramientas con latencia y permisos por grupo, Sesiones y Seguridad con
AuthorizationGate, proyectos recientes y modal de autorización). Ajustes, Memoria, Skills, Traza, Motor,
Reglas y Proyecto siguen disponibles desde el menú ⋮ de Sesiones.
