package com.nuvio.app.features.player

data class DesktopCustomShaderOption(
    val path: String,
    val label: String,
    val fileName: String,
)

internal expect object DesktopCustomShaderCatalog {
    fun availableShaders(pathsText: String): List<DesktopCustomShaderOption>
}

/**
 * Parses a persisted custom shader selection string into an ordered, deduplicated list of paths.
 *
 * Newline-delimited so Windows drive letters and `;`-free paths stay unambiguous, while any
 * legacy single-path value parses directly as a one-element list.
 */
internal fun parseSelectedCustomShaderPaths(raw: String): List<String> =
    raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()

internal fun encodeSelectedCustomShaderPaths(paths: List<String>): String =
    paths.asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString("\n")

internal fun toggleSelectedCustomShaderPath(
    currentSelectedPaths: List<String>,
    targetPath: String,
): List<String> {
    val trimmed = targetPath.trim()
    if (trimmed.isEmpty()) return currentSelectedPaths
    val normalized = currentSelectedPaths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return if (trimmed in normalized) {
        normalized.filterNot { it == trimmed }
    } else {
        normalized + trimmed
    }
}

internal fun customShaderSelectionLabel(
    selectedPaths: List<String>,
    available: List<DesktopCustomShaderOption>,
): String {
    if (selectedPaths.isEmpty()) return ""
    val byPath = available.associateBy { it.path }
    val firstName = byPath[selectedPaths.first()]?.fileName
        ?: selectedPaths.first().substringAfterLast('\\').substringAfterLast('/')
    return if (selectedPaths.size == 1) firstName else "$firstName +${selectedPaths.size - 1}"
}

