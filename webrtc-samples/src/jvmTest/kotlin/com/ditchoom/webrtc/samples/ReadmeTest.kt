package com.ditchoom.webrtc.samples

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every Kotlin block of the README is code of this module, line for line (indentation aside). A block nothing compiles is wrong a release
 * later.
 */
class ReadmeTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private val sources =
        File(root, "webrtc-samples/src")
            .walk()
            .filter { it.extension == "kt" }
            .map { file -> file.readLines().map(String::trim).filter(String::isNotEmpty) }
            .toList()

    private fun kotlinBlocks(document: String): List<List<String>> =
        File(root, document)
            .readText()
            .split("```kotlin\n")
            .drop(1)
            .map {
                it
                    .substringBefore("\n```")
                    .lines()
                    .map(String::trim)
                    .filter(String::isNotEmpty)
            }.filterNot { it.first() == "dependencies {" }

    private fun List<String>.contains(block: List<String>) = windowed(block.size).any { it == block }

    @Test
    fun everyBlockIsCompiled() {
        val blocks = kotlinBlocks("README.md")
        assertTrue(blocks.size >= 5, "this found ${blocks.size} blocks, so it does not see them")
        for (block in blocks) assertTrue(sources.any { it.contains(block) }, "no sample has this block:\n${block.joinToString("\n")}")
    }

    /** A public signature with a type an application must not use would be one it cannot call. */
    @Test
    fun noPublicSignatureNamesAnInternalType() {
        val dumps =
            root
                .listFiles()
                .orEmpty()
                .map { File(it, "api/jvm/${it.name}.api") }
                .filter { it.isFile }
                // What is synthetic is the compiler's own, and nobody calls it.
                .map { it.readLines().filterNot { line -> " synthetic " in line }.joinToString("\n") }
        assertTrue(dumps.size >= 7, "${dumps.size} dumps")
        val declared = dumps.flatMap { DECLARED.findAll(it) }.map { it.groupValues[1] }.toSet()
        val named = dumps.flatMap { NAMED.findAll(it) }.map { it.groupValues[1] }.toSet()
        assertEquals(emptySet(), named - declared)
    }

    private companion object {
        val DECLARED = Regex("""^public .*?(?:class|interface) (com/ditchoom/webrtc/\S+)""", RegexOption.MULTILINE)
        val NAMED = Regex("""L(com/ditchoom/webrtc/[\w/$]+);""")
    }
}
