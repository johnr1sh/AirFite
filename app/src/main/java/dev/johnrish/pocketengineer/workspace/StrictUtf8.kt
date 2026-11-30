package dev.johnrish.pocketengineer.workspace

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Decodes workspace text without silently replacing malformed UTF-8 byte sequences.
 *
 * Replacing malformed bytes with U+FFFD would change the source text and its fingerprint. That is
 * especially dangerous for a future patch writer, so workspace reads fail closed instead.
 */
object StrictUtf8 {
    fun decode(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (error: CharacterCodingException) {
        throw IllegalArgumentException("File is not valid UTF-8 text.", error)
    }
}
