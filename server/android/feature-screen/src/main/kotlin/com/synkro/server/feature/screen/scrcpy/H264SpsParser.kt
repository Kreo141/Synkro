package com.synkro.server.feature.screen.scrcpy

import com.synkro.server.core.server.stream.SbspProtocol

/**
 * Pure-Kotlin Annex-B H.264 / H.265 SPS dimension extractor used to detect live width/height
 * changes when Android rotates portrait <-> landscape and scrcpy-server emits a new
 * `FLAG_CONFIG` extradata packet (Task S-08).
 */
data class ParsedVideoDimensions(
    val width: Int,
    val height: Int,
)

object VideoSpsDimensionParser {

    fun parseDimensions(codecId: Int, extradata: ByteArray): ParsedVideoDimensions? = when (codecId) {
        SbspProtocol.CODEC_H264 -> parseH264AnnexB(extradata)
        SbspProtocol.CODEC_H265 -> parseH265AnnexB(extradata)
        else -> null
    }

    fun parseH264AnnexB(extradata: ByteArray): ParsedVideoDimensions? {
        for (nal in splitAnnexBNalUnits(extradata)) {
            if (nal.isEmpty()) continue
            val nalUnitType = nal[0].toInt() and 0x1F
            if (nalUnitType == 7) { // SPS
                val rbsp = removeEmulationPreventionBytes(nal, offset = 1)
                return runCatching { parseH264SpsRbsp(rbsp) }.getOrNull()
            }
        }
        return null
    }

    fun parseH265AnnexB(extradata: ByteArray): ParsedVideoDimensions? {
        for (nal in splitAnnexBNalUnits(extradata)) {
            if (nal.size < 2) continue
            val nalUnitType = (nal[0].toInt() ushr 1) and 0x3F
            if (nalUnitType == 33) { // HEVC SPS
                val rbsp = removeEmulationPreventionBytes(nal, offset = 2)
                return runCatching { parseH265SpsRbsp(rbsp) }.getOrNull()
            }
        }
        return null
    }

    private fun parseH264SpsRbsp(rbsp: ByteArray): ParsedVideoDimensions? {
        val reader = BitReader(rbsp)
        val profileIdc = reader.readBits(8)
        reader.skipBits(8) // constraint_set flags + reserved
        reader.skipBits(8) // level_idc
        reader.readUE() // seq_parameter_set_id

        var chromaFormatIdc = 1
        var separateColourPlaneFlag = 0
        if (profileIdc in HIGH_PROFILES) {
            chromaFormatIdc = reader.readUE()
            if (chromaFormatIdc == 3) {
                separateColourPlaneFlag = reader.readBits(1)
            }
            reader.readUE() // bit_depth_luma_minus8
            reader.readUE() // bit_depth_chroma_minus8
            reader.skipBits(1) // qpprime_y_zero_transform_bypass_flag
            val seqScalingMatrixPresent = reader.readBits(1)
            if (seqScalingMatrixPresent == 1) {
                val count = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until count) {
                    val listPresent = reader.readBits(1)
                    if (listPresent == 1) {
                        skipH264ScalingList(reader, if (i < 6) 16 else 64)
                    }
                }
            }
        }

        reader.readUE() // log2_max_frame_num_minus4
        val picOrderCntType = reader.readUE()
        if (picOrderCntType == 0) {
            reader.readUE() // log2_max_pic_order_cnt_lsb_minus4
        } else if (picOrderCntType == 1) {
            reader.skipBits(1) // delta_pic_order_always_zero_flag
            reader.readSE() // offset_for_non_ref_pic
            reader.readSE() // offset_for_top_to_bottom_field
            val numRefFramesInCycle = reader.readUE()
            repeat(numRefFramesInCycle) { reader.readSE() }
        }

        reader.readUE() // max_num_ref_frames
        reader.skipBits(1) // gaps_in_frame_num_value_allowed_flag

        val picWidthInMbsMinus1 = reader.readUE()
        val picHeightInMapUnitsMinus1 = reader.readUE()
        val frameMbsOnlyFlag = reader.readBits(1)
        if (frameMbsOnlyFlag == 0) {
            reader.skipBits(1) // mb_adaptive_frame_field_flag
        }
        reader.skipBits(1) // direct_8x8_inference_flag

        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        val frameCroppingFlag = reader.readBits(1)
        if (frameCroppingFlag == 1) {
            cropLeft = reader.readUE()
            cropRight = reader.readUE()
            cropTop = reader.readUE()
            cropBottom = reader.readUE()
        }

        val chromaArrayType = if (separateColourPlaneFlag == 0) chromaFormatIdc else 0
        val subWidthC = if (chromaArrayType == 1 || chromaArrayType == 2) 2 else 1
        val subHeightC = if (chromaArrayType == 1) 2 else 1
        val cropUnitX = if (chromaArrayType == 0) 1 else subWidthC
        val cropUnitY = if (chromaArrayType == 0) (2 - frameMbsOnlyFlag) else subHeightC * (2 - frameMbsOnlyFlag)

        val width = (picWidthInMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * cropUnitX
        val height = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16 - (cropTop + cropBottom) * cropUnitY

        if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
            return null
        }
        return ParsedVideoDimensions(width = width, height = height)
    }

    private fun parseH265SpsRbsp(rbsp: ByteArray): ParsedVideoDimensions? {
        val reader = BitReader(rbsp)
        reader.skipBits(4) // sps_video_parameter_set_id
        val maxSubLayersMinus1 = reader.readBits(3)
        reader.skipBits(1) // sps_temporal_id_nesting_flag

        // profile_tier_level(1, maxSubLayersMinus1)
        reader.skipBits(2) // general_profile_space
        reader.skipBits(1) // general_tier_flag
        reader.skipBits(5) // general_profile_idc
        reader.skipBits(32) // general_profile_compatibility_flag
        reader.skipBits(48) // general_constraint_indicator_flags
        reader.skipBits(8) // general_level_idc

        val subLayerProfilePresent = BooleanArray(maxSubLayersMinus1)
        val subLayerLevelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            subLayerProfilePresent[i] = reader.readBits(1) == 1
            subLayerLevelPresent[i] = reader.readBits(1) == 1
        }
        if (maxSubLayersMinus1 > 0) {
            for (i in maxSubLayersMinus1 until 8) {
                reader.skipBits(2)
            }
        }
        for (i in 0 until maxSubLayersMinus1) {
            if (subLayerProfilePresent[i]) {
                reader.skipBits(88)
            }
            if (subLayerLevelPresent[i]) {
                reader.skipBits(8)
            }
        }

        reader.readUE() // sps_seq_parameter_set_id
        val chromaFormatIdc = reader.readUE()
        if (chromaFormatIdc == 3) {
            reader.skipBits(1) // separate_colour_plane_flag
        }
        var width = reader.readUE()
        var height = reader.readUE()
        val conformanceWindowFlag = reader.readBits(1)
        if (conformanceWindowFlag == 1) {
            val cropLeft = reader.readUE()
            val cropRight = reader.readUE()
            val cropTop = reader.readUE()
            val cropBottom = reader.readUE()
            val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
            val subHeightC = if (chromaFormatIdc == 1) 2 else 1
            width -= (cropLeft + cropRight) * subWidthC
            height -= (cropTop + cropBottom) * subHeightC
        }

        if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
            return null
        }
        return ParsedVideoDimensions(width = width, height = height)
    }

    private fun skipH264ScalingList(reader: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = reader.readSE()
                nextScale = (lastScale + deltaScale + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    private fun splitAnnexBNalUnits(data: ByteArray): List<ByteArray> {
        val units = mutableListOf<ByteArray>()
        var i = 0
        var nalStart = -1
        while (i < data.size) {
            val startCodeLen = when {
                i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                i + 2 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (startCodeLen > 0) {
                if (nalStart >= 0 && i > nalStart) {
                    units.add(data.copyOfRange(nalStart, i))
                }
                i += startCodeLen
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart >= 0 && nalStart < data.size) {
            units.add(data.copyOfRange(nalStart, data.size))
        }
        return units
    }

    private fun removeEmulationPreventionBytes(nal: ByteArray, offset: Int): ByteArray {
        val out = ByteArray(nal.size - offset)
        var outLen = 0
        var zeros = 0
        for (i in offset until nal.size) {
            val b = nal[i]
            if (zeros == 2 && b == 0x03.toByte()) {
                zeros = 0
                continue
            }
            out[outLen++] = b
            zeros = if (b == 0.toByte()) zeros + 1 else 0
        }
        return out.copyOf(outLen)
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0

        fun readBits(count: Int): Int {
            var result = 0
            for (i in 0 until count) {
                val byteIdx = bitPos ushr 3
                if (byteIdx >= data.size) {
                    throw IllegalStateException("Unexpected end of SPS bitstream")
                }
                val shift = 7 - (bitPos and 7)
                val bit = (data[byteIdx].toInt() ushr shift) and 1
                result = (result shl 1) or bit
                bitPos++
            }
            return result
        }

        fun skipBits(count: Int) {
            bitPos += count
            if ((bitPos ushr 3) > data.size) {
                throw IllegalStateException("Unexpected end of SPS bitstream")
            }
        }

        fun readUE(): Int {
            var leadingZeros = 0
            while (readBits(1) == 0) {
                leadingZeros++
                if (leadingZeros > 31) {
                    throw IllegalStateException("Invalid Exp-Golomb code")
                }
            }
            if (leadingZeros == 0) return 0
            val suffix = readBits(leadingZeros)
            return ((1 shl leadingZeros) - 1) + suffix
        }

        fun readSE(): Int {
            val codeNum = readUE()
            return if ((codeNum and 1) == 1) {
                (codeNum + 1) ushr 1
            } else {
                -(codeNum ushr 1)
            }
        }
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
}
