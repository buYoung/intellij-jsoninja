package com.livteam.jsoninja.services.treesitter

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class TreeSitterWasmBytecodeCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun emptyCacheFileIsReplacedAndReadableAcrossRuntimeRestarts() {
        val directory = folder.root.toPath()
        fun cache() = TreeSitterWasmRuntime.WasmBytecodeCache { directory }
        cache().putIfAbsent("module", byteArrayOf(1))
        val file = folder.root.listFiles()!!.single().toPath()
        Files.write(file, byteArrayOf())

        val restarted = cache()
        assertNull(restarted.get("module"))
        val compiled = byteArrayOf(2, 3, 4)
        restarted.putIfAbsent("module", compiled)
        assertArrayEquals(compiled, cache().get("module"))
        cache().putIfAbsent("module", byteArrayOf(5))
        assertArrayEquals(compiled, cache().get("module"))
    }
}
