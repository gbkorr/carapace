package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.opencode.OpenCodeBackend

/**
 * This flavor's agent (Backends.current): OpenCode (package `opencode`, in this source set only).
 * Carapace's twin of this file is in src/carapace.
 */
internal object Flavor {
    val backend: AgentBackend get() = OpenCodeBackend
}
