# Nanotec Agent — vertical de seguridad corregida

> v0.2: ver [docs/ARREGLOS_v0.2.md](docs/ARREGLOS_v0.2.md) (instalación, proveedores, chat y herramientas).

Proyecto creado a partir de los documentos `Nanotec_A.txt` y las correcciones
`Nanotec_A1/B2/B3/B4_Gemini_Hydrogen.txt`. Esta entrega implementa la **primera vertical
compilable y probada**, no afirma que todo el agente Nanotec esté terminado.

## Módulos

| Módulo | Contenido |
|---|---|
| `core-security` | AuthorizationGate, tokens de 30 s y un solo uso, reglas administradas, WriteService/EditService, DNS público y sanitización |
| `core-model` | Puerto ModelClient y `compact(CompactRequest)` con `maxOutputTokens` obligatorio |
| `core-tools` | ToolRegistry, archivos, shell, Git, Web, MCP y 15 capacidades Android con autorización en el servicio |
| `core-agent` | AgentLoop completo y `SessionExecutionCoordinator` con wake/resume/interrupt/awaitIdle y mutex por sesión |
| `core-mcp` | Transportes STDIO, HTTP+SSE y WebSocket, correlación JSON-RPC, reconexión y autorización por tool |
| `core-memory` | `KeystoreSecretVault` para API keys y cabeceras MCP cifradas con Android Keystore |

`core-memory` depende de `core-security`, `core-model` y `core-agent`; ninguno de esos módulos
depende de `core-memory`. No hay ciclo Room/DAO en el núcleo JVM.

## Compilación local

Requisitos: JDK 17. El wrapper descarga Gradle 8.9 y valida el checksum SHA-256 de la distribución.

```bash
./gradlew :core-security:test :core-memory:compileDebugKotlin
```

Para construir todos los artefactos incluidos:

```bash
./gradlew :core-security:test :core-model:build :core-tools:build   :core-agent:build :core-memory:assembleDebug
```

## Correcciones clave

- Deserialización de cabeceras con `MapSerializer(String.serializer(), String.serializer())`;
  no queda el fragmento inválido `Json.decodeFromString>(raw)`.
- `kotlinx-coroutines-test:1.9.0` y JUnit 4.13.2 incluidos.
- `deny` tiene prioridad sobre allow; después se evalúan exactitud, longitud literal,
  recencia y alcance. `MANAGED_ADMIN` es una extensión de Nanotec.
- Revisión persistente de reglas consultada al consumir tokens y releída tras guardar
  `ALLOW_SESSION`/`ALLOW_PROJECT`.
- `SecureDirectoryStream<*>` con cast explícito y chequeo de `target.parent`.
- Escritura temporal, backup, comprobación de symlinks y rename final.
- DNS validado en cada lookup y redirects automáticos desactivados.
- Errores inesperados de archivos convertidos en mensajes genéricos seguros.

El detalle y las limitaciones están en [docs/CORRECTIONS.md](docs/CORRECTIONS.md).

## Límites de esta entrega

- No es un APK ni una aplicación UI completa.
- No se simula un `web_fetch`: el cliente seguro configura DNS y redirects, pero el ejecutor
  HTTP multi-paso todavía debe implementarse con nueva autorización por redirect.
- SecureDirectoryStream reduce la ventana TOCTOU; el fallback portable no elimina toda carrera
  de intercambio de directorios en el kernel.
- Los adaptadores concretos de proveedores LLM, Room y la UI son fases posteriores.
- La reconexión MCP es deliberada y limitada; antes de usarla con herramientas no idempotentes
  debe añadirse una clave de idempotencia extremo a extremo para evitar repetir efectos.
- Las pruebas de Keystore requieren dispositivo/emulador Android; CI compila el módulo pero no
  ejecuta aquí pruebas instrumentadas.

## CI

GitHub Actions ejecuta las pruebas JVM y `core-memory:assembleDebug`, y publica JAR/AAR y
reportes de pruebas como artefactos. Los secretos locales de Termux no forman parte del repositorio.
