package com.nanotec.core.security

/**
 * Modo de acceso a archivos y procesos.
 *
 * openAccess = false (por defecto en la librería y en los tests): rutas relativas confinadas a
 * projectRoot, sin symlinks.
 * openAccess = true (lo activa la app): igual que OpenCode, el agente puede usar rutas absolutas
 * y salir del directorio del proyecto; el único límite es lo que Android permita al proceso.
 */
object AccessPolicy {
    @Volatile
    var openAccess: Boolean = false
}
