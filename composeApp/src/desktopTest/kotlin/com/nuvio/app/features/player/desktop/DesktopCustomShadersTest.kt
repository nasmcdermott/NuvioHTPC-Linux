package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.DesktopCustomShaderOption
import com.nuvio.app.features.player.customShaderSelectionLabel
import com.nuvio.app.features.player.encodeSelectedCustomShaderPaths
import com.nuvio.app.features.player.parseSelectedCustomShaderPaths
import com.nuvio.app.features.player.toggleSelectedCustomShaderPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopCustomShadersTest {

    @Test
    fun `selected paths parse, encode, and toggle preserving order`() {
        val single = parseSelectedCustomShaderPaths("C:\\Shaders\\a.glsl")
        assertEquals(listOf("C:\\Shaders\\a.glsl"), single)

        val added = toggleSelectedCustomShaderPath(single, "C:\\Shaders\\b.glsl")
        assertEquals(listOf("C:\\Shaders\\a.glsl", "C:\\Shaders\\b.glsl"), added)

        val encoded = encodeSelectedCustomShaderPaths(added)
        assertEquals("C:\\Shaders\\a.glsl\nC:\\Shaders\\b.glsl", encoded)
        assertEquals(added, parseSelectedCustomShaderPaths(encoded))

        val removedFirst = toggleSelectedCustomShaderPath(added, "C:\\Shaders\\a.glsl")
        assertEquals(listOf("C:\\Shaders\\b.glsl"), removedFirst)

        val removedAll = toggleSelectedCustomShaderPath(removedFirst, "C:\\Shaders\\b.glsl")
        assertEquals(emptyList(), removedAll)
    }

    @Test
    fun `selection label names single shader or first shader with count`() {
        val options = listOf(
            DesktopCustomShaderOption("C:\\s\\1080p_Combo2.glsl", "1080p_Combo2", "1080p_Combo2.glsl"),
            DesktopCustomShaderOption("C:\\s\\acnet.glsl", "acnet", "acnet.glsl"),
        )
        assertEquals("", customShaderSelectionLabel(emptyList(), options))
        assertEquals("1080p_Combo2.glsl", customShaderSelectionLabel(listOf("C:\\s\\1080p_Combo2.glsl"), options))
        assertEquals(
            "1080p_Combo2.glsl +1",
            customShaderSelectionLabel(listOf("C:\\s\\1080p_Combo2.glsl", "C:\\s\\acnet.glsl"), options),
        )
    }

    @Test
    fun `shaderChain joins multiple selected glsl files in selection order`() {
        val dir = Files.createTempDirectory("nuvio-custom-shaders-test").toFile()
        try {
            val first = dir.resolve("a_first.glsl").apply { writeText("// a") }
            val second = dir.resolve("b_second.glsl").apply { writeText("// b") }
            val third = dir.resolve("c_third.hook").apply { writeText("// c") }

            val selected = encodeSelectedCustomShaderPaths(listOf(third.absolutePath, first.absolutePath))
            val chain = DesktopCustomShaders.shaderChain(dir.absolutePath, selected)
            assertEquals("${third.absolutePath};${first.absolutePath}", chain)

            // Blank selection keeps the legacy fallback to the first discovered shader.
            assertEquals(first.absolutePath, DesktopCustomShaders.shaderChain(dir.absolutePath, ""))

            // Missing files are dropped while surviving selected shaders stay in order.
            val withMissing = encodeSelectedCustomShaderPaths(
                listOf(second.absolutePath, dir.resolve("missing.glsl").absolutePath, third.absolutePath),
            )
            assertEquals(
                "${second.absolutePath};${third.absolutePath}",
                DesktopCustomShaders.shaderChain(dir.absolutePath, withMissing),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
