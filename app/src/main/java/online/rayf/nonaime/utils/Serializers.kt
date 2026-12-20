/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.utils

import android.graphics.Rect
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement

object RectSerializer : KSerializer<Rect> {

    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("Rect") {
        element<Int>("bottom")
        element<Int>("left")
        element<Int>("right")
        element<Int>("top")
    }

    override fun serialize(encoder: Encoder, value: Rect) {
        encoder.encodeStructure(descriptor) {
            encodeIntElement(descriptor, 0, value.bottom)
            encodeIntElement(descriptor, 1, value.left)
            encodeIntElement(descriptor, 2, value.right)
            encodeIntElement(descriptor, 3, value.top)
        }
    }

    override fun deserialize(decoder: Decoder): Rect = decoder.decodeStructure(descriptor) {
        var bottom = -1
        var left = -1
        var right = -1
        var top = -1
        while (true) {
            when (val index = decodeElementIndex(descriptor)) {
                0 -> bottom = decodeIntElement(descriptor, 0)
                1 -> left = decodeIntElement(descriptor, 1)
                2 -> right = decodeIntElement(descriptor, 2)
                3 -> top = decodeIntElement(descriptor, 3)
                CompositeDecoder.DECODE_DONE -> break
                else -> error("Unexpected index: $index")
            }
        }
        Rect(left, top, right, bottom)
    }
}

class NostalgicSerializer<T, U>(
    private val serializer: KSerializer<T>,
    private val f: (JsonElement) -> U
) : KSerializer<Pair<T, U>> {

    override val descriptor: SerialDescriptor = serializer.descriptor

    override fun deserialize(decoder: Decoder): Pair<T, U> {
        val json = (decoder as JsonDecoder).decodeJsonElement()
        return Json.decodeFromJsonElement(serializer, json) to f(json)
    }

    override fun serialize(encoder: Encoder, value: Pair<T, U>) {
        serializer.serialize(encoder, value.first)
    }
}
