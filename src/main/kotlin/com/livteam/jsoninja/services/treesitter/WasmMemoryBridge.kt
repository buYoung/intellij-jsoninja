package com.livteam.jsoninja.services.treesitter

import com.dylibso.chicory.runtime.Memory
import java.nio.charset.StandardCharsets

class WasmMemoryBridge(
    private val runtimeHandle: TreeSitterWasmRuntime.RuntimeHandle,
) {
    private companion object {
        const val MAX_RESULT_BYTES = 16 * 1024 * 1024
    }

    data class BufferSlice(
        val pointer: Int,
        val length: Int,
    )

    fun writeUtf8String(value: String): BufferSlice {
        if (value.isEmpty()) {
            return BufferSlice(pointer = 0, length = 0)
        }
        return writeUtf8Bytes(value.toByteArray(StandardCharsets.UTF_8))
    }

    fun writeUtf8Bytes(bytes: ByteArray): BufferSlice {
        if (bytes.isEmpty()) {
            return BufferSlice(pointer = 0, length = 0)
        }

        val pointer = runtimeHandle.call(runtimeHandle.alloc, bytes.size.toLong()).toInt()
        check(pointer > 0) { "Failed to allocate WASM memory for input text." }
        val buffer = BufferSlice(pointer = pointer, length = bytes.size)
        validate(buffer)
        try {
            runtimeHandle.memory.write(pointer, bytes)
            return buffer
        } catch (failure: Throwable) {
            try {
                releaseBuffer(buffer)
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    fun readUtf8Bytes(bufferSlice: BufferSlice): ByteArray {
        validate(bufferSlice, MAX_RESULT_BYTES)
        if (bufferSlice.length == 0) return ByteArray(0)
        return runtimeHandle.memory.readBytes(bufferSlice.pointer, bufferSlice.length)
    }

    fun readUtf8String(bufferSlice: BufferSlice): String {
        validate(bufferSlice, MAX_RESULT_BYTES)
        if (bufferSlice.length == 0) return ""
        return runtimeHandle.memory.readString(bufferSlice.pointer, bufferSlice.length, StandardCharsets.UTF_8)
    }

    fun releaseBuffer(bufferSlice: BufferSlice) {
        if (runtimeHandle.retired || bufferSlice.length == 0) return
        validate(bufferSlice)
        runtimeHandle.call(runtimeHandle.dealloc, bufferSlice.pointer.toLong(), bufferSlice.length.toLong())
    }

    private fun validate(slice: BufferSlice, maxLength: Int = Int.MAX_VALUE) {
        val memoryBytes = runtimeHandle.memory.pages().toLong() * Memory.PAGE_SIZE
        if (slice.length !in 0..maxLength || slice.pointer.toLong() + slice.length > memoryBytes ||
            (slice.length > 0 && slice.pointer <= 0)
        ) {
            runtimeHandle.retire()
            throw IllegalStateException("Invalid WASM buffer")
        }
    }

    fun unpackPointerLength(packedValue: Long): BufferSlice {
        val pointer = (packedValue ushr 32).toInt()
        val length = (packedValue and 0xffffffffL).toInt()
        return BufferSlice(pointer = pointer, length = length)
    }

    fun isErrorCode(packedValue: Long): Boolean {
        return (packedValue ushr 32) == 0L && packedValue.toInt() != 0
    }

    fun readLastErrorMessage(): String {
        val packedValue = runtimeHandle.call(runtimeHandle.getLastError)
        if (packedValue == 0L) {
            return ""
        }

        val bufferSlice = unpackPointerLength(packedValue)
        return try {
            readUtf8String(bufferSlice)
        } finally {
            releaseBuffer(bufferSlice)
        }
    }
}
