package com.example.util

/**
 * Compact, self-contained QR Code Matrix generator in pure Kotlin.
 * Supports Byte-mode encoding with Reed-Solomon error correction (Version 1 to 4).
 * Perfect for generating Wi-Fi and Proxy configuration QR codes on device.
 */
object QrGenerator {

    fun generateQrMatrix(text: String): Array<BooleanArray> {
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        val len = bytes.size

        // Select version (1 = 21x21, 2 = 25x25, 3 = 29x29, 4 = 33x33)
        val version = when {
            len <= 14 -> 1
            len <= 26 -> 2
            len <= 42 -> 3
            else -> 4
        }
        val size = 17 + 4 * version
        val matrix = Array(size) { BooleanArray(size) }
        val reserved = Array(size) { BooleanArray(size) }

        // Finder patterns at (0,0), (size-7, 0), (0, size-7)
        fun placeFinderPattern(row: Int, col: Int) {
            for (r in -1..7) {
                for (c in -1..7) {
                    val cr = row + r
                    val cc = col + c
                    if (cr in 0 until size && cc in 0 until size) {
                        reserved[cr][cc] = true
                        val inSquare = (r in 0..6 && c in 0..6)
                        val isBorder = (r == 0 || r == 6 || c == 0 || c == 6)
                        val isCenter = (r in 2..4 && c in 2..4)
                        matrix[cr][cc] = inSquare && (isBorder || isCenter)
                    }
                }
            }
        }

        placeFinderPattern(0, 0)
        placeFinderPattern(size - 7, 0)
        placeFinderPattern(0, size - 7)

        // Timing patterns
        for (i in 8 until size - 8) {
            val bit = (i % 2 == 0)
            if (!reserved[6][i]) {
                matrix[6][i] = bit
                reserved[6][i] = true
            }
            if (!reserved[i][6]) {
                matrix[i][6] = bit
                reserved[i][6] = true
            }
        }

        // Dark module
        matrix[4 * version + 9][8] = true
        reserved[4 * version + 9][8] = true

        // Reserve format info area
        for (i in 0..8) {
            if (i < size) {
                reserved[8][i] = true
                reserved[i][8] = true
                reserved[8][size - 1 - i] = true
                reserved[size - 1 - i][8] = true
            }
        }

        // Build bitstream: Mode (0100 for Byte mode) + Length (8 bits) + Data bytes + Terminator
        val bitList = ArrayList<Boolean>()
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                bitList.add(((value shr i) and 1) == 1)
            }
        }

        // Mode 0100 (Byte mode)
        appendBits(4, 4)
        // Length 8 bits (for versions 1-9 in byte mode)
        appendBits(len, 8)
        // Payload bytes
        for (b in bytes) {
            appendBits(b.toInt() and 0xFF, 8)
        }
        // Terminator (up to 4 zeros)
        val dataCapacityBytes = when (version) {
            1 -> 19
            2 -> 34
            3 -> 55
            else -> 80
        }
        val targetDataBits = dataCapacityBytes * 8
        val termZeros = minOf(4, targetDataBits - bitList.size)
        repeat(termZeros) { bitList.add(false) }

        // Pad to byte boundary
        while (bitList.size % 8 != 0 && bitList.size < targetDataBits) {
            bitList.add(false)
        }

        // Pad with 0xEC and 0x11 until targetDataBits
        var padByte = 0xEC
        while (bitList.size < targetDataBits) {
            appendBits(padByte, 8)
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }

        // Convert bits into bytes
        val dataCodewords = ByteArray(dataCapacityBytes)
        for (i in 0 until dataCapacityBytes) {
            var b = 0
            for (j in 0 until 8) {
                val idx = i * 8 + j
                if (idx < bitList.size && bitList[idx]) {
                    b = b or (1 shl (7 - j))
                }
            }
            dataCodewords[i] = b.toByte()
        }

        // Generate Reed-Solomon Error Correction Code
        val ecCapacityBytes = when (version) {
            1 -> 7
            2 -> 10
            3 -> 15
            else -> 20
        }
        val ecCodewords = calculateReedSolomon(dataCodewords, ecCapacityBytes)

        // Combine data and EC into full bitstream
        val totalBitStream = ArrayList<Boolean>()
        for (b in dataCodewords) {
            for (i in 7 downTo 0) {
                totalBitStream.add(((b.toInt() shr i) and 1) == 1)
            }
        }
        for (b in ecCodewords) {
            for (i in 7 downTo 0) {
                totalBitStream.add(((b.toInt() shr i) and 1) == 1)
            }
        }

        // Place data modules in matrix (serpentine from right to left, 2 columns at a time)
        var bitIndex = 0
        var right = size - 1
        var upwards = true

        while (right > 0) {
            if (right == 6) right-- // Skip vertical timing pattern column

            val rows = if (upwards) (size - 1 downTo 0) else (0 until size)
            for (r in rows) {
                for (colOffset in 0..1) {
                    val c = right - colOffset
                    if (!reserved[r][c]) {
                        val bit = if (bitIndex < totalBitStream.size) totalBitStream[bitIndex++] else false
                        // Mask pattern 0: (row + col) % 2 == 0
                        val maskBit = ((r + c) % 2 == 0)
                        matrix[r][c] = bit xor maskBit
                    }
                }
            }
            upwards = !upwards
            right -= 2
        }

        // Apply format information: Level M, Mask 000 (101010000010010 XOR 101010000010010)
        // Standard format string for (EC Level M, Mask 0): 101010000010010
        val formatBits = intArrayOf(1, 0, 1, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 1, 0)
        // Place along top-left finder
        for (i in 0..5) matrix[8][i] = (formatBits[i] == 1)
        matrix[8][7] = (formatBits[6] == 1)
        matrix[8][8] = (formatBits[7] == 1)
        matrix[7][8] = (formatBits[8] == 1)
        for (i in 9..14) matrix[14 - i][8] = (formatBits[i] == 1)

        // Place along other finders
        for (i in 0..7) matrix[size - 1 - i][8] = (formatBits[i] == 1)
        for (i in 8..14) matrix[8][size - 15 + i] = (formatBits[i] == 1)

        return matrix
    }

    /**
     * Galois Field GF(256) Reed-Solomon error correction calculation
     */
    private fun calculateReedSolomon(data: ByteArray, ecCount: Int): ByteArray {
        val exp = IntArray(512)
        val log = IntArray(256)
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            exp[i + 255] = x
            log[x] = i
            x = (x shl 1)
            if (x >= 256) x = x xor 0x11D
        }

        fun gfMul(a: Int, b: Int): Int {
            if (a == 0 || b == 0) return 0
            return exp[log[a] + log[b]]
        }

        // Generator polynomial for ecCount roots
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) {
            val root = exp[i]
            val nextGen = IntArray(gen.size + 1)
            for (j in gen.indices) {
                nextGen[j] = nextGen[j] xor gfMul(gen[j], root)
                nextGen[j + 1] = nextGen[j + 1] xor gen[j]
            }
            gen = nextGen
        }

        // Remainder division
        val remainder = IntArray(ecCount)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor remainder[0]
            for (j in 0 until ecCount - 1) {
                remainder[j] = remainder[j + 1] xor gfMul(gen[gen.size - 1 - j], factor)
            }
            remainder[ecCount - 1] = gfMul(gen[0], factor)
        }

        val result = ByteArray(ecCount)
        for (i in 0 until ecCount) {
            result[i] = remainder[i].toByte()
        }
        return result
    }
}
