package io.github.yuroyami.archivekodec.codec

/** The whole codec behind ZIP [method], or null. */
fun CodecRegistry.zipCodec(method: Int): Codec? = methodCodec("zip", method.toString())?.let { byId(it) }

/** This registry with [codec], and with ZIP [method] bound to it. */
fun CodecRegistry.withZip(codec: Codec, method: Int): CodecRegistry = with(codec).withMethod("zip", method.toString(), codec.id)
