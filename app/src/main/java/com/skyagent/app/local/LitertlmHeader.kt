package com.skyagent.app.local

import java.io.File
import java.io.RandomAccessFile

/**
 * v1.1.5: `.litertlm` 파일(LiteRT-LM FlatBuffer 헤더)에서 `min_runtime_version` 을 직접 읽는다.
 *
 *  - 파일 앞 32바이트 preamble: "LITERTLM"(8) · major/minor/patch(uint32×3, 12) · padding(4) ·
 *    header_end_offset(uint64, 24..31)
 *  - 32바이트부터 `header_end_offset` 까지가 LiteRTLMMetaData FlatBuffer 이고, 그 안의
 *    `section_metadata.objects` 에서 `data_type == 5 (LlmMetadataProto)` 섹션을 찾는다.
 *  - 그 섹션(protobuf `LlmMetadata`)의 field 14(length-delimited string)가 `min_runtime_version` 이다.
 *    (예: Gemma 4 E2B/E4B `.litertlm` → "0.20.0", Gemma 3 1B INT4 → 없음)
 *
 * 앱에 내장된 LiteRT-LM 은 0.21.0 이므로, 모델이 이보다 높은 런타임을 요구하면
 * 네이티브(SIGSEGV/SIGABRT)로 앱이 강제 종료되기 전에 여기서 미리 차단한다.
 */
object LitertlmHeader {

    /** 앱에 내장된 litertlm-android 버전과 맞춘다 (app/build.gradle.kts). */
    const val RUNTIME_VERSION = "0.21.0"

    /** v1.1.6: 모델이 스스로 선언한 기능(추론 태그·네이티브 도구 호출·비전 입력). */
    data class ModelCapabilities(
        val supportsThinking: Boolean = false,
        val supportsFunctionCalling: Boolean = false,
        val hasVision: Boolean = false
    )

    private const val MAGIC = "LITERTLM"
    private const val MAX_HEADER_BYTES = 4 * 1024 * 1024L
    private const val MAX_SECTION_BYTES = 1024 * 1024L
    private const val SECTION_TYPE_LLM_METADATA_PROTO = 5
    private const val FIELD_MIN_RUNTIME_VERSION = 14

    // v1.1.6: LlmMetadata 프로토콜 필드 번호
    private const val FIELD_SUPPORTS_THINKING = 11
    private const val FIELD_SUPPORTS_FUNCTION_CALLING = 12
    private const val FIELD_TOOL_CALL_CONFIG = 15

    /** `.litertlm` 헤더의 `min_runtime_version`. 없거나 읽을 수 없거나 `.litertlm` 이 아니면 null. */
    fun readMinRuntimeVersion(file: File): String? {
        return try {
            val data = readLlmMetadata(file) ?: return null
            parseMinRuntimeVersionProto(data)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v1.1.6: `.litertlm` 메타데이터에서 기능 선언을 읽는다.
     *  - Gemma 4 E2B/E4B 메타데이터: supports_thinking=true, supports_function_calling=true,
     *    도구 호출 토큰(`<|tool_call>`)·이미지 토큰(`<|image>`) 포함 → 셋 다 true
     *  - Gemma 3 1B: 메타데이터에 해당 필드·토큰 없음 → 모두 false (텍스트 전용·JSON 프롬프트 모드)
     */
    fun readCapabilities(file: File): ModelCapabilities {
        return try {
            val data = readLlmMetadata(file) ?: return ModelCapabilities()
            var thinking = false
            var functionCalling = false
            var vision = containsAscii(data, 0, data.size, "<|image>")
            var p = 0
            while (p < data.size) {
                var key = 0L
                var shift = 0
                while (true) {
                    if (p >= data.size || shift > 63) return ModelCapabilities(thinking, functionCalling, vision)
                    val c = data[p++].toInt() and 0xFF
                    key = key or ((c and 0x7F).toLong() shl shift)
                    if (c and 0x80 == 0) break
                    shift += 7
                }
                val field = (key ushr 3).toInt()
                val wire = (key and 7L).toInt()
                when (wire) {
                    0 -> {
                        var v = 0L
                        var s = 0
                        while (true) {
                            if (p >= data.size || s > 63) return ModelCapabilities(thinking, functionCalling, vision)
                            val c = data[p++].toInt() and 0xFF
                            v = v or ((c and 0x7F).toLong() shl s)
                            if (c and 0x80 == 0) break
                            s += 7
                        }
                        if (field == FIELD_SUPPORTS_THINKING && v != 0L) thinking = true
                        if (field == FIELD_SUPPORTS_FUNCTION_CALLING && v != 0L) functionCalling = true
                    }
                    1 -> p += 8
                    2 -> {
                        var len = 0L
                        var s = 0
                        while (true) {
                            if (p >= data.size || s > 63) return ModelCapabilities(thinking, functionCalling, vision)
                            val c = data[p++].toInt() and 0xFF
                            len = len or ((c and 0x7F).toLong() shl s)
                            if (c and 0x80 == 0) break
                            s += 7
                        }
                        if (len < 0L || len > data.size.toLong() || p + len.toInt() > data.size) {
                            return ModelCapabilities(thinking, functionCalling, vision)
                        }
                        val end = p + len.toInt()
                        if (field == FIELD_TOOL_CALL_CONFIG) functionCalling = true
                        if (!functionCalling && containsAscii(data, p, end, "<|tool_call>")) functionCalling = true
                        p = end
                    }
                    5 -> p += 4
                    else -> return ModelCapabilities(thinking, functionCalling, vision)
                }
            }
            ModelCapabilities(thinking, functionCalling, vision)
        } catch (_: Throwable) {
            ModelCapabilities()
        }
    }

    private fun containsAscii(buf: ByteArray, from: Int, to: Int, needle: String): Boolean {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (n.isEmpty() || to - from < n.size) return false
        val last = to - n.size
        var i = from.coerceAtLeast(0)
        val limit = last.coerceAtMost(buf.size - n.size)
        outer@ while (i <= limit) {
            if (buf[i] == n[0]) {
                var j = 1
                while (j < n.size) {
                    if (buf[i + j] != n[j]) {
                        i++
                        continue@outer
                    }
                    j++
                }
                return true
            }
            i++
        }
        return false
    }

    /** `.litertlm` 안의 LlmMetadataProto 섹션 바이트. 없거나 읽을 수 없으면 null. */
    private fun readLlmMetadata(file: File): ByteArray? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 32L) return null
                val preamble = ByteArray(32)
                raf.readFully(preamble)
                if (String(preamble, 0, 8, Charsets.US_ASCII) != MAGIC) return null
                val headerEnd = leU64(preamble, 24)
                if (headerEnd <= 32L || headerEnd > MAX_HEADER_BYTES || headerEnd > raf.length()) return null
                val headerSize = (headerEnd - 32L).toInt()
                val header = ByteArray(headerSize)
                raf.readFully(header)
                val section = findLlmMetadataSection(header) ?: return null
                val begin = section.first
                val len = (section.second - begin).coerceAtMost(MAX_SECTION_BYTES)
                if (begin < 0L || len <= 0L || begin + len > raf.length()) return null
                val data = ByteArray(len.toInt())
                raf.seek(begin)
                raf.readFully(data)
                data
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** a > b 이면 양수, 같으면 0, a < b 이면 음수. (예: "0.20.0" < "0.21.0") */
    fun compareRuntimeVersions(a: String, b: String): Int {
        val pa = a.trim().split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trim().split('.').map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /** 모델이 앱 내장 런타임(0.21.0)보다 높은 버전을 요구하는지. */
    fun requiresNewerRuntime(minRuntime: String?): Boolean =
        !minRuntime.isNullOrBlank() && compareRuntimeVersions(minRuntime, RUNTIME_VERSION) > 0

    /** 차단 사유 문구. 호환되면 null. */
    fun compatibilityError(file: File): String? {
        val min = readMinRuntimeVersion(file) ?: return null
        if (!requiresNewerRuntime(min)) return null
        return "'${file.name}' 모델은 LiteRT-LM 런타임 $min 이상이 필요해요. " +
            "이 앱의 내장 런타임은 $RUNTIME_VERSION 이라 이 모델을 열면 앱이 강제 종료될 수 있어 미리 차단했어요. " +
            "호환되는 다른 모델을 사용하거나 앱 업데이트를 기다려 주세요."
    }

    // ---------------------------------------------------------------- FlatBuffer / Protobuf 파서

    private fun findLlmMetadataSection(buf: ByteArray): Pair<Long, Long>? {
        if (buf.size < 8) return null
        val root = leU32(buf, 0).toInt()
        if (root < 0 || root + 4 > buf.size) return null
        // LiteRTLMMetaData: field 1 = section_metadata
        val smField = tableField(buf, root, 1) ?: return null
        val sm = smField + leU32(buf, smField).toInt()
        if (sm < 0 || sm + 4 > buf.size) return null
        // SectionMetadata: field 0 = objects: [SectionObject]
        val vecField = tableField(buf, sm, 0) ?: return null
        val vec = vecField + leU32(buf, vecField).toInt()
        if (vec < 0 || vec + 4 > buf.size) return null
        val count = leU32(buf, vec).toInt()
        if (count <= 0 || count > 4096) return null
        for (i in 0 until count) {
            val elem = vec + 4 + i * 4
            if (elem + 4 > buf.size) break
            val table = elem + leU32(buf, elem).toInt()
            if (table < 0 || table + 4 > buf.size) continue
            // SectionObject: field 1 = begin_offset(ulong), field 2 = end_offset(ulong), field 3 = data_type(ubyte)
            val beginField = tableField(buf, table, 1) ?: continue
            val endField = tableField(buf, table, 2) ?: continue
            val typeField = tableField(buf, table, 3) ?: continue
            if (beginField + 8 > buf.size || endField + 8 > buf.size || typeField >= buf.size) continue
            val type = buf[typeField].toInt() and 0xFF
            if (type == SECTION_TYPE_LLM_METADATA_PROTO) {
                val begin = leU64(buf, beginField)
                val end = leU64(buf, endField)
                if (end > begin) return begin to end
            }
        }
        return null
    }

    private fun tableField(buf: ByteArray, table: Int, fieldIndex: Int): Int? {
        if (table < 0 || table + 4 > buf.size) return null
        val vtable = table - leI32(buf, table)
        if (vtable < 0 || vtable + 4 > buf.size) return null
        val vtableSize = leU16(buf, vtable)
        val slot = 4 + fieldIndex * 2
        if (slot + 2 > vtableSize || vtable + slot + 2 > buf.size) return null
        val off = leU16(buf, vtable + slot)
        if (off == 0) return null
        val pos = table + off
        if (pos < 0 || pos >= buf.size) return null
        return pos
    }

    private fun parseMinRuntimeVersionProto(buf: ByteArray): String? {
        var p = 0
        while (p < buf.size) {
            var key = 0L
            var shift = 0
            while (true) {
                if (p >= buf.size || shift > 63) return null
                val c = buf[p++].toInt() and 0xFF
                key = key or ((c and 0x7F).toLong() shl shift)
                if (c and 0x80 == 0) break
                shift += 7
            }
            val field = (key ushr 3).toInt()
            val wire = (key and 7L).toInt()
            when (wire) {
                0 -> { // varint
                    while (true) {
                        if (p >= buf.size) return null
                        if (buf[p++].toInt() and 0x80 == 0) break
                    }
                }
                1 -> p += 8
                2 -> {
                    var len = 0L
                    var s = 0
                    while (true) {
                        if (p >= buf.size || s > 63) return null
                        val c = buf[p++].toInt() and 0xFF
                        len = len or ((c and 0x7F).toLong() shl s)
                        if (c and 0x80 == 0) break
                        s += 7
                    }
                    if (len < 0L || p + len > buf.size) return null
                    if (field == FIELD_MIN_RUNTIME_VERSION) {
                        return String(buf, p, len.toInt(), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                    }
                    p += len.toInt()
                }
                5 -> p += 4
                else -> return null
            }
        }
        return null
    }

    private fun leU16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun leI32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun leU32(b: ByteArray, o: Int): Long =
        leI32(b, o).toLong() and 0xFFFFFFFFL

    private fun leU64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((b[o + i].toLong() and 0xFFL) shl (8 * i))
        }
        return v
    }
}
