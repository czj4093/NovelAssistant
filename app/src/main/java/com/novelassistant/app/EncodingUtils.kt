package com.novelassistant.app

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class DetectedText(
    val text: String,
    val charset: Charset,
    val charsetName: String
)

/**
 * 文本编码识别。
 *
 * 顺序：UTF-8 BOM → UTF-16 BOM → 严格 UTF-8 校验 → GBK 兜底。
 * 覆盖原文件时沿用这里识别出的编码，避免 GBK 老 txt 被写成乱码。
 */
object EncodingUtils {

    private val UTF_8: Charset = Charset.forName("UTF-8")
    private val GBK: Charset = Charset.forName("GBK")

    fun detect(bytes: ByteArray): DetectedText {
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            val body = bytes.copyOfRange(3, bytes.size)
            return DetectedText(
                text = String(body, UTF_8),
                charset = UTF_8,
                charsetName = "UTF-8 (BOM)"
            )
        }

        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                val cs = Charset.forName("UTF-16LE")
                return DetectedText(String(bytes, cs), cs, "UTF-16LE")
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                val cs = Charset.forName("UTF-16BE")
                return DetectedText(String(bytes, cs), cs, "UTF-16BE")
            }
        }

        if (isValidUtf8(bytes)) {
            return DetectedText(String(bytes, UTF_8), UTF_8, "UTF-8")
        }

        return DetectedText(String(bytes, GBK), GBK, "GBK")
    }

    /** 用严格模式校验：能完整解码才算 UTF-8，否则判为 GBK。 */
    private fun isValidUtf8(bytes: ByteArray): Boolean {
        return try {
            UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (e: CharacterCodingException) {
            false
        }
    }
}
