package com.livteam.jsoninja.services.random

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.actions.GenerateRandomJsonAction
import com.livteam.jsoninja.services.RandomJsonDataCreator
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationConfig
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationMode
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import net.datafaker.Faker

class RandomJsonOutputReliabilityTest : BasePlatformTestCase() {
    fun testCatalogDistinguishesFileNamesRelativeFilesAbsoluteFilesAndDirectories() {
        val generator = RandomJsonPrimitiveGenerator(Random(42), Faker(Locale.ENGLISH, java.util.Random(42)))
        val definitions = RandomJsonKeyCatalog.entries.associateBy { it.key }
        fun value(key: String) = generator.generate(requireNotNull(definitions.getValue(key).rule)) as String
        repeat(10) {
            assertFalse(value("fileName").contains('/'))
            assertTrue(value("relativePath").matches(Regex("[^/]+/[^/]+")))
            assertTrue(value("filePath").matches(Regex("/data/[^/]+/[^/]+")))
            assertTrue(value("absolutePath").matches(Regex("/data/[^/]+/[^/]+")))
            assertTrue(value("directoryPath").matches(Regex("/data/[^/.]+")))
        }
    }

    fun testOnlyJson5OutputInStrictJsonTabNeedsANewTab() {
        val strict = JsonGenerationConfig()
        val json5 = strict.copy(isJson5 = true)
        val commented = strict.copy(
            generationMode = JsonGenerationMode.SCHEMA,
            schemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL_COMMENTED,
        )
        for (extension in listOf(null, "json5", "json", "JSON")) {
            val isStrict = extension.equals("json", ignoreCase = true)
            assertFalse(GenerateRandomJsonAction.requiresJson5Tab(strict, extension))
            assertEquals(isStrict, GenerateRandomJsonAction.requiresJson5Tab(json5, extension))
            assertEquals(isStrict, GenerateRandomJsonAction.requiresJson5Tab(commented, extension))
        }
    }

    fun testJson5CommentRenderingPropagatesCancellation() {
        val creator = RandomJsonDataCreator()
        var checks = 0
        val failure = runCatching {
            creator.applyJson5Features("[\n1,\n2,\n3\n]") {
                if (++checks == 3) throw CancellationException("stop")
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(3, checks)
    }
}
