package io.github.gbkorr.carapace

/**
 * This flavor's agent (Backends.current). Carapace runs Claude Code ([ClaudeBackend], in main);
 * OpenCarapace's twin of this file (src/opencarapace/java/…/Flavor.kt) names OpenCode's backend,
 * whose code is only in that flavor's source set.
 */
internal object Flavor {
    val backend: AgentBackend get() = ClaudeBackend
}
