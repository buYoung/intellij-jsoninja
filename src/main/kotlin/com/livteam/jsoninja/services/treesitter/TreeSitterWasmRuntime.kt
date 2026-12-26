package com.livteam.jsoninja.services.treesitter

import com.dylibso.chicory.compiler.Cache
import com.dylibso.chicory.compiler.InterpreterFallback
import com.dylibso.chicory.compiler.MachineFactoryCompiler
import com.dylibso.chicory.runtime.ExportFunction
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Machine
import com.dylibso.chicory.runtime.Memory
import com.dylibso.chicory.runtime.Store
import com.dylibso.chicory.wasi.WasiOptions
import com.dylibso.chicory.wasi.WasiPreview1
import com.dylibso.chicory.wasm.ChicoryException
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.function.Function

object TreeSitterWasmRuntime {
    private const val WASM_RESOURCE_PATH = "wasm/tree-sitter/tree-sitter.wasm"
    private const val PLUGIN_CACHE_DIR_NAME = "jsoninja"
    private const val WASM_CACHE_DIR_NAME = "wasm-cache"
    private const val CACHE_FORMAT_VERSION = "chicory-1.7.5-v1"
    private val LOG = logger<TreeSitterWasmRuntime>()

    private const val MAX_PAGES = 128 * 1024 * 1024 / Memory.PAGE_SIZE
    private const val RETAINED_PAGES = 48 * 1024 * 1024 / Memory.PAGE_SIZE

    data class RuntimeHandle(
        val instance: Instance,
        val memory: Memory,
        val alloc: ExportFunction,
        val dealloc: ExportFunction,
        val analyzeSource: ExportFunction,
        val getLastError: ExportFunction,
    ) {
        private val transactionLock = ReentrantLock()
        private val wasi = AtomicReference<WasiPreview1?>()
        private var cancellation: (() -> Unit)? = null
        @Volatile
        internal var retired = false
            private set

        internal fun attach(wasi: WasiPreview1) {
            this.wasi.set(wasi)
        }

        internal fun retire() {
            retired = true
            if (!transactionLock.isLocked) closeQuietly(wasi.getAndSet(null))
        }

        internal fun checkpoint() {
            if (retired) throw CancellationException("WASM runtime disposed")
            cancellation?.invoke()
        }

        internal fun call(function: ExportFunction, vararg args: Long): Long {
            try {
                return function.apply(*args)?.firstOrNull() ?: 0L
            } catch (failure: Throwable) {
                // A trap or a host exception can unwind past guest destructors and stack restoration.
                retire()
                throw failure
            }
        }

        fun <T> withTransaction(checkCancellation: () -> Unit, action: () -> T): T {
            transactionLock.acquire(checkCancellation)
            try {
                cancellation = checkCancellation
                checkpoint()
                return action()
            } catch (trap: ChicoryException) {
                retire()
                throw trap
            } finally {
                cancellation = null
                if (memory.pages() > RETAINED_PAGES) retired = true
                transactionLock.unlock()
                if (retired) closeQuietly(wasi.getAndSet(null))
            }
        }
    }

    private data class CompiledModule(
        val wasm: WasmModule,
        val machineFactory: Function<Instance, Machine>?,
    )

    // Prefer the last used slot so sequential previews never allocate a second linear memory.
    private class RuntimePool {
        val primary = AtomicReference<RuntimeHandle?>()
        private val slots = listOf(primary, AtomicReference<RuntimeHandle?>())
        private val available = LinkedBlockingDeque<AtomicReference<RuntimeHandle?>>(slots.size).apply { addAll(slots) }
        private val initLock = ReentrantLock()
        private var module: CompiledModule? = null
        @Volatile
        private var closed = false

        fun get(slot: AtomicReference<RuntimeHandle?>, checkCancellation: () -> Unit): RuntimeHandle {
            slot.get()?.takeUnless { it.retired }?.let { return it }
            initLock.acquire(checkCancellation)
            try {
                slot.get()?.takeUnless { it.retired }?.let { return it }
                if (closed) throw CancellationException("WASM runtime disposed")
                val compiled = module ?: compileModule().also { module = it }
                checkCancellation()
                val handle = createRuntime(compiled)
                slot.set(handle)
                if (closed) {
                    slot.getAndSet(null)?.retire()
                    throw CancellationException("WASM runtime disposed")
                }
                return handle
            } finally {
                initLock.unlock()
            }
        }

        fun <T> use(checkCancellation: () -> Unit, action: (RuntimeHandle) -> T): T {
            while (true) {
                checkCancellation()
                if (closed) throw CancellationException("WASM runtime disposed")
                val slot = available.pollFirst(25, TimeUnit.MILLISECONDS) ?: continue
                try {
                    val handle = get(slot, checkCancellation)
                    return handle.withTransaction(checkCancellation) { action(handle) }
                } finally {
                    val used = slot.get()
                    if (used?.retired == true) slot.compareAndSet(used, null)
                    available.addFirst(slot)
                }
            }
        }

        fun close() {
            closed = true
            slots.forEach { it.getAndSet(null)?.retire() }
        }
    }

    private fun ReentrantLock.acquire(checkCancellation: () -> Unit) {
        do {
            checkCancellation()
        } while (!tryLock(25, TimeUnit.MILLISECONDS))
    }

    private val pool = AtomicReference(RuntimePool())
    private val bytecodeCache = WasmBytecodeCache(::resolveCacheDirectory)

    fun getOrCreate(): RuntimeHandle {
        ensureUnloadCleanupRegistered()
        val current = pool.get()
        return current.get(current.primary) {}
    }

    internal fun <T> withRuntime(checkCancellation: () -> Unit, action: (RuntimeHandle) -> T): T {
        ensureUnloadCleanupRegistered()
        return pool.get().use(checkCancellation, action)
    }

    fun clear() {
        pool.getAndSet(RuntimePool()).close()
    }

    internal fun clearAll() {
        clear()
        bytecodeCache.clearInMemory()
    }

    private fun ensureUnloadCleanupRegistered() {
        val application = ApplicationManager.getApplication() ?: return
        if (!application.isDisposed) {
            application.getService(TreeSitterWasmRuntimeCleanupService::class.java)
        }
    }

    private fun compileModule(): CompiledModule {
        val moduleStream = checkNotNull(javaClass.classLoader.getResourceAsStream(WASM_RESOURCE_PATH)) {
            "Bundled tree-sitter WASM module not found at $WASM_RESOURCE_PATH"
        }
        val wasmModule = moduleStream.use(Parser::parse)
        return CompiledModule(wasmModule, compileMachineFactory(wasmModule))
    }

    private fun createRuntime(compiled: CompiledModule): RuntimeHandle {
        val wasi = WasiPreview1.builder().withOptions(
            WasiOptions.builder()
                .withStdin(ByteArrayInputStream(ByteArray(0)))
                .withStdout(OutputStream.nullOutputStream())
                .withStderr(OutputStream.nullOutputStream())
                .build()
        ).build()
        try {
            var checkpoint: () -> Unit = {}
            val functions = wasi.toHostFunctions().map { function ->
                if (function.name() != "sched_yield") function
                else HostFunction(function.module(), function.name(), function.functionType()) { _, _ ->
                    // The guest has one thread. Yield to the cancellation check, not the OS scheduler.
                    checkpoint()
                    longArrayOf(0L)
                }
            }
            val limits = compiled.wasm.memorySection().orElseThrow().getMemory(0).limits()
            val store = Store().addFunction(*functions.toTypedArray())
            val instance = store.instantiate("tree-sitter-wasm") { imports ->
                val builder = Instance.builder(compiled.wasm)
                    .withImportValues(imports)
                    .withMemoryLimits(MemoryLimits(limits.initialPages(), minOf(limits.maximumPages(), MAX_PAGES)))
                compiled.machineFactory?.let { builder.withMachineFactory(it) }
                builder.build()
            }
            val handle = RuntimeHandle(
                instance = instance,
                memory = checkNotNull(instance.memory()),
                alloc = instance.export("alloc"),
                dealloc = instance.export("dealloc"),
                analyzeSource = instance.export("analyze_source"),
                getLastError = instance.export("get_last_error"),
            )
            handle.attach(wasi)
            checkpoint = handle::checkpoint
            return handle
        } catch (failure: Throwable) {
            closeQuietly(wasi)
            throw failure
        }
    }

    private fun compileMachineFactory(wasmModule: WasmModule): Function<Instance, Machine>? {
        val digest = wasmModule.digest()
        var loadedFromCache = false
        val trackingCache = object : Cache {
            override fun get(key: String): ByteArray? {
                val cachedBytes = bytecodeCache.get(key)
                if (cachedBytes != null) {
                    loadedFromCache = true
                }
                return cachedBytes
            }

            override fun putIfAbsent(key: String, data: ByteArray) {
                bytecodeCache.putIfAbsent(key, data)
            }
        }

        try {
            return MachineFactoryCompiler.builder(wasmModule)
                .withInterpreterFallback(InterpreterFallback.SILENT)
                .withCache(trackingCache)
                .compile()
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (processCanceledException: ProcessCanceledException) {
            throw processCanceledException
        } catch (error: Throwable) {
            if (error is VirtualMachineError) throw error
            if (loadedFromCache && digest != null) {
                LOG.warn("Failed to load cached tree-sitter WASM bytecode; recompiling fresh.", error)
                bytecodeCache.evict(digest)
                try {
                    return MachineFactoryCompiler.builder(wasmModule)
                        .withInterpreterFallback(InterpreterFallback.SILENT)
                        .withCache(bytecodeCache)
                        .compile()
                } catch (retryCancellation: CancellationException) {
                    throw retryCancellation
                } catch (retryPce: ProcessCanceledException) {
                    throw retryPce
                } catch (retryError: Throwable) {
                    if (retryError is VirtualMachineError) throw retryError
                    LOG.warn(
                        "Tree-sitter WASM bytecode compilation failed after cache eviction; falling back to interpreter.",
                        retryError,
                    )
                    return null
                }
            }
            LOG.warn("Tree-sitter WASM bytecode compilation failed; falling back to interpreter.", error)
            return null
        }
    }

    private fun closeQuietly(wasi: WasiPreview1?) {
        if (wasi == null) return
        try {
            wasi.close()
        } catch (_: Throwable) {
            // WASI instance only wraps in-memory null streams; ignore shutdown noise.
        }
    }

    private fun resolveCacheDirectory(): Path? {
        val application = ApplicationManager.getApplication() ?: return null
        if (application.isUnitTestMode || application.isDisposed) {
            return null
        }
        val systemPath = try {
            PathManager.getSystemPath()
        } catch (_: Throwable) {
            return null
        }
        if (systemPath.isNullOrBlank()) {
            return null
        }
        return Path.of(systemPath, PLUGIN_CACHE_DIR_NAME, WASM_CACHE_DIR_NAME)
    }

    internal class WasmBytecodeCache(private val cacheDirectory: () -> Path?) : Cache {
        private val inMemoryCache = ConcurrentHashMap<String, ByteArray>()

        override fun get(key: String): ByteArray? {
            inMemoryCache[key]?.let { return it }
            val diskFile = resolveDiskCacheFile(key) ?: return null
            if (!Files.isRegularFile(diskFile)) {
                return null
            }
            return try {
                val bytes = Files.readAllBytes(diskFile)
                if (bytes.isEmpty()) {
                    null
                } else {
                    inMemoryCache.putIfAbsent(key, bytes)
                    bytes
                }
            } catch (error: IOException) {
                LOG.warn("Failed to read cached tree-sitter WASM bytecode from $diskFile.", error)
                null
            } catch (error: SecurityException) {
                LOG.warn("Permission denied reading cached tree-sitter WASM bytecode from $diskFile.", error)
                null
            }
        }

        override fun putIfAbsent(key: String, data: ByteArray) {
            if (data.isEmpty()) return
            inMemoryCache.putIfAbsent(key, data)
            val diskFile = resolveDiskCacheFile(key) ?: return
            val cacheDir = diskFile.parent ?: return
            var tempFile: Path? = null
            try {
                // An empty file is a cache miss; retain it only until the replacement is fully written.
                if (Files.isRegularFile(diskFile) && Files.size(diskFile) > 0L) return
                Files.createDirectories(cacheDir)
                tempFile = Files.createTempFile(cacheDir, ".tmp-wasm-", ".jar")
                Files.write(tempFile, data)
                moveAtomicallyOrReplace(tempFile, diskFile)
                tempFile = null
            } catch (error: IOException) {
                LOG.warn("Failed to persist tree-sitter WASM bytecode cache to $diskFile.", error)
            } catch (error: SecurityException) {
                LOG.warn("Permission denied writing tree-sitter WASM bytecode cache to $diskFile.", error)
            } finally {
                if (tempFile != null) {
                    try {
                        Files.deleteIfExists(tempFile)
                    } catch (_: IOException) {
                        // Best-effort cleanup for interrupted temp writes.
                    }
                }
            }
        }

        fun evict(key: String) {
            inMemoryCache.remove(key)
            val diskFile = resolveDiskCacheFile(key) ?: return
            try {
                Files.deleteIfExists(diskFile)
            } catch (_: IOException) {
                // Best-effort cleanup of corrupt cache artifact.
            } catch (_: SecurityException) {
                // Ignore if disk cache path is read-only.
            }
        }

        fun clearInMemory() {
            inMemoryCache.clear()
        }

        private fun resolveDiskCacheFile(key: String): Path? {
            val fileName = "$CACHE_FORMAT_VERSION-jdk${Runtime.version().feature()}-${sha256Hex(key)}.jar"
            return cacheDirectory()?.resolve(fileName)
        }

        private fun moveAtomicallyOrReplace(source: Path, target: Path) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        private fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
            val hexChars = CharArray(digest.size * 2)
            val alphabet = "0123456789abcdef"
            for (index in digest.indices) {
                val unsignedByte = digest[index].toInt() and 0xFF
                hexChars[index * 2] = alphabet[unsignedByte ushr 4]
                hexChars[index * 2 + 1] = alphabet[unsignedByte and 0x0F]
            }
            return String(hexChars)
        }
    }
}

@Service(Service.Level.APP)
internal class TreeSitterWasmRuntimeCleanupService : Disposable {
    override fun dispose() {
        TreeSitterWasmRuntime.clearAll()
    }
}
