package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.ByteOrder

// D8 replaces a call of a handle with an exception for apps that support Android versions below 8.
private val ON_ANDROID: Boolean = System.getProperty("java.vm.name") == "Dalvik"

// Java 9 can view a byte array as numbers, and this code also runs on Java 8, so the views are
// looked up. The JIT compiles a call of a constant handle to one memory access.
private val GET_INT: MethodHandle? = view(IntArray::class.java, "GET")
private val GET_LONG: MethodHandle? = view(LongArray::class.java, "GET")
private val SET_INT: MethodHandle? = view(IntArray::class.java, "SET")
private val SET_LONG: MethodHandle? = view(LongArray::class.java, "SET")

/** `VarHandle.get` or `set` of a little-endian view of byte arrays as [array], or null before Java 9 and on Android. */
private fun view(array: Class<*>, access: String): MethodHandle? = if (ON_ANDROID) null else try {
    val varHandle = MethodHandles::class.java.getMethod("byteArrayViewVarHandle", Class::class.java, ByteOrder::class.java)
        .invoke(null, array, ByteOrder.LITTLE_ENDIAN)
    val mode = Class.forName("java.lang.invoke.VarHandle\$AccessMode")
    val handle = Class.forName("java.lang.invoke.VarHandle").getMethod("toMethodHandle", mode)
        .invoke(varHandle, mode.getField(access).get(null)) as MethodHandle
    // A call must name the exact type of the handle, and Kotlin calls a setter as one that returns Any?.
    if (access == "SET") handle.asType(MethodType.methodType(Any::class.java, handle.type().parameterArray())) else handle
} catch (e: ReflectiveOperationException) {
    null
} catch (e: RuntimeException) {
    null
} catch (e: LinkageError) {
    null
}

internal actual val wideSteps: Boolean = GET_LONG != null && SET_LONG != null
internal actual val callLength: Int get() = 12

@ArchiveKodecSpi public actual fun readI32Le(bytes: ByteArray, offset: Int): Int =
    if (GET_INT != null) GET_INT.invokeExact(bytes, offset) as Int else plainReadI32(bytes, offset)

@ArchiveKodecSpi public actual fun readI64Le(bytes: ByteArray, offset: Int): Long =
    if (GET_LONG != null) GET_LONG.invokeExact(bytes, offset) as Long else plainReadI64(bytes, offset)

@ArchiveKodecSpi public actual fun writeI32Le(bytes: ByteArray, offset: Int, value: Int) {
    if (SET_INT != null) SET_INT.invokeExact(bytes, offset, value) as Any? else plainWriteI32(bytes, offset, value)
}

@ArchiveKodecSpi public actual fun writeI64Le(bytes: ByteArray, offset: Int, value: Long) {
    if (SET_LONG != null) SET_LONG.invokeExact(bytes, offset, value) as Any? else plainWriteI64(bytes, offset, value)
}

@ArchiveKodecSpi public actual fun copy8(from: ByteArray, fromAt: Int, to: ByteArray, at: Int): Unit = writeI64Le(to, at, readI64Le(from, fromAt))

@ArchiveKodecSpi public actual fun hash64(bytes: ByteArray, offset: Int, shift: Int, primeHigh: Int, primeLow: Int, bits: Int): Int =
    longHash64(bytes, offset, shift, primeHigh, primeLow, bits)
