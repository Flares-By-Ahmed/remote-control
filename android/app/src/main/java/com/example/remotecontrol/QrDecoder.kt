package com.example.remotecontrol

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Small pure-Kotlin QR decoder for pairing codes (byte mode, ECC level L,
 * versions 1..6). It matches the QR encoder in agent/remotecontrol/qr.py.
 *
 * Steps: binarize the luminance frame (Otsu), find the three finder patterns,
 * sample the module grid through a 4-point perspective transform (3 finders +
 * the alignment pattern), read the format bits, unmask, de-interleave and
 * run Reed-Solomon correction, then parse the byte-mode text.
 */
object QrDecoder {
    private class BitMatrix(val width: Int, val height: Int) {
        val dark = BooleanArray(width * height)
        operator fun get(x: Int, y: Int): Boolean =
            x in 0 until width && y in 0 until height && dark[y * width + x]
    }

    private data class Finder(
        var x: Double,
        var y: Double,
        var module: Double,
        var count: Int,
    )

    private data class Triple(val tl: Finder, val tr: Finder, val bl: Finder)

    // version: data codewords per block, ec codewords per block, block count
    private val BLOCKS = mapOf(
        1 to intArrayOf(19, 7, 1),
        2 to intArrayOf(34, 10, 1),
        3 to intArrayOf(55, 15, 1),
        4 to intArrayOf(80, 20, 1),
        5 to intArrayOf(108, 26, 1),
        6 to intArrayOf(68, 18, 2),
    )

    /**
     * Decode a QR code from an 8-bit luminance frame. Null if none is found.
     * A tilted or partly blurred frame can give several plausible finder
     * triples or versions, so try the best few of each before giving up.
     */
    fun decodeLuma(luma: ByteArray, width: Int, height: Int): String? {
        if (width < 21 || height < 21 || luma.size < width * height) return null
        val image = binarize(luma, width, height)
        val finders = findFinderPatterns(image)
        if (finders.size < 3) return null
        for (triple in pickTriples(finders, MAX_TRIPLES)) {
            val module = (triple.tl.module + triple.tr.module + triple.bl.module) / 3.0
            if (module <= 0.0) continue
            val legH = hypot(triple.tr.x - triple.tl.x, triple.tr.y - triple.tl.y)
            val legV = hypot(triple.bl.x - triple.tl.x, triple.bl.y - triple.tl.y)
            val estDim = (legH + legV) / (2.0 * module) + 7.0
            val versions = (1..6)
                .map { it to abs((4 * it + 17) - estDim) }
                .filter { it.second <= VERSION_TOLERANCE }
                .sortedBy { it.second }
                .take(MAX_VERSIONS)
            for ((version, _) in versions) {
                val text = decodeWithVersion(image, triple, module, version)
                if (text != null) return text
            }
        }
        return null
    }

    private const val MAX_TRIPLES = 4
    private const val MAX_VERSIONS = 2
    private const val VERSION_TOLERANCE = 6.0

    private fun decodeWithVersion(
        image: BitMatrix,
        t: Triple,
        module: Double,
        version: Int,
    ): String? {
        val dim = 4 * version + 17
        val legH = hypot(t.tr.x - t.tl.x, t.tr.y - t.tl.y)
        val legV = hypot(t.bl.x - t.tl.x, t.bl.y - t.tl.y)
        val span = (dim - 7).toDouble()
        val ux = (t.tr.x - t.tl.x) / span
        val uy = (t.tr.y - t.tl.y) / span
        val vx = (t.bl.x - t.tl.x) / span
        val vy = (t.bl.y - t.tl.y) / span
        // Fourth correspondence: the alignment pattern center or, for version 1,
        // the parallelogram point opposite the top-left finder.
        val src = ArrayList<DoubleArray>()
        val dst = ArrayList<DoubleArray>()
        src.add(doubleArrayOf(3.5, 3.5)); dst.add(doubleArrayOf(t.tl.x, t.tl.y))
        src.add(doubleArrayOf(dim - 3.5, 3.5)); dst.add(doubleArrayOf(t.tr.x, t.tr.y))
        src.add(doubleArrayOf(3.5, dim - 3.5)); dst.add(doubleArrayOf(t.bl.x, t.bl.y))
        if (version >= 2) {
            val uc = dim - 10.0
            val predX = t.tl.x + ux * uc + vx * uc
            val predY = t.tl.y + uy * uc + vy * uc
            val center = findAlignment(image, predX, predY, module)
            src.add(doubleArrayOf(dim - 6.5, dim - 6.5))
            dst.add(doubleArrayOf(center?.first ?: predX, center?.second ?: predY))
        } else {
            src.add(doubleArrayOf(dim - 3.5, dim - 3.5))
            dst.add(doubleArrayOf(t.tr.x + t.bl.x - t.tl.x, t.tr.y + t.bl.y - t.tl.y))
        }
        val h = homography(
            Array(4) { src[it] },
            Array(4) { dst[it] },
        ) ?: return null
        val grid = Array(dim) { BooleanArray(dim) }
        for (r in 0 until dim) {
            for (c in 0 until dim) {
                val u = c + 0.5
                val v = r + 0.5
                val den = h[6] * u + h[7] * v + 1.0
                if (abs(den) < 1e-12) continue
                val x = ((h[0] * u + h[1] * v + h[2]) / den).roundToInt()
                val y = ((h[3] * u + h[4] * v + h[5]) / den).roundToInt()
                grid[r][c] = image[x, y]
            }
        }
        if (legH <= 0.0 || legV <= 0.0) return null
        return decodeMatrix(grid, version)
    }

    /** Decode already-sampled modules (true = dark). Used by tests. */
    fun decodeMatrix(matrix: Array<BooleanArray>, version: Int): String? {
        val size = 4 * version + 17
        if (matrix.size != size) return null
        val fmt = readFormat(matrix, size) ?: return null
        val ecc = fmt.first
        val mask = fmt.second
        if (ecc != 1) return null // this app only generates ECC level L
        val perEcBlocks = BLOCKS[version] ?: return null
        val per = perEcBlocks[0]
        val ecLen = perEcBlocks[1]
        val blocks = perEcBlocks[2]
        val totalCodewords = blocks * (per + ecLen)
        val codewords = IntArray(totalCodewords)
        var bitPos = 0
        var current = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) {
                right = 5
            }
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!isFunction(x, y, size, version)) {
                        var bit = matrix[y][x]
                        if (maskApplies(mask, x, y)) bit = !bit
                        current = (current shl 1) or (if (bit) 1 else 0)
                        bitPos++
                        if (bitPos and 7 == 0) {
                            val index = (bitPos ushr 3) - 1
                            if (index < totalCodewords) codewords[index] = current
                            current = 0
                        }
                    }
                }
            }
            right -= 2
        }
        if (bitPos < totalCodewords * 8) return null
        // De-interleave blocks.
        val dataBlocks = Array(blocks) { IntArray(per) }
        val ecBlocks = Array(blocks) { IntArray(ecLen) }
        var pos = 0
        for (i in 0 until per) {
            for (b in 0 until blocks) dataBlocks[b][i] = codewords[pos++]
        }
        for (i in 0 until ecLen) {
            for (b in 0 until blocks) ecBlocks[b][i] = codewords[pos++]
        }
        val out = IntArray(blocks * per)
        for (b in 0 until blocks) {
            val block = IntArray(per + ecLen)
            System.arraycopy(dataBlocks[b], 0, block, 0, per)
            System.arraycopy(ecBlocks[b], 0, block, per, ecLen)
            val fixed = ReedSolomon.correct(block, ecLen) ?: return null
            System.arraycopy(fixed, 0, out, b * per, per)
        }
        return parseByteStream(out)
    }

    private fun parseByteStream(codewords: IntArray): String? {
        val totalBits = codewords.size * 8
        var pos = 0
        fun readBits(n: Int): Int? {
            if (pos + n > totalBits) return null
            var v = 0
            repeat(n) {
                val bit = (codewords[pos ushr 3] shr (7 - (pos and 7))) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }
        val mode = readBits(4) ?: return null
        if (mode != 0b0100) return null // byte mode only
        val length = readBits(8) ?: return null
        if (pos + length * 8 > totalBits) return null
        val bytes = ByteArray(length)
        for (i in 0 until length) bytes[i] = (readBits(8) ?: return null).toByte()
        return String(bytes, Charsets.UTF_8)
    }

    // -- function module map --------------------------------------------------

    private fun isFunction(x: Int, y: Int, size: Int, version: Int): Boolean {
        if (x == 6 || y == 6) return true
        if (x <= 8 && y <= 8) return true
        if (x >= size - 8 && y <= 8) return true
        if (x <= 8 && y >= size - 8) return true
        if (version >= 2) {
            val c = size - 7
            if (abs(x - c) <= 2 && abs(y - c) <= 2) return true
        }
        return false
    }

    private fun maskApplies(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (x / 3 + y / 2) % 2 == 0
        5 -> (x * y) % 2 + (x * y) % 3 == 0
        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
    }

    private fun formatBits(data: Int): Int {
        var rem = data
        repeat(10) {
            rem = (rem shl 1) xor ((rem shr 9) * 0x537)
        }
        return ((data shl 10) or rem) xor 0x5412 and 0x7FFF
    }

    private fun readFormat(matrix: Array<BooleanArray>, size: Int): Pair<Int, Int>? {
        fun g(x: Int, y: Int): Int = if (matrix[y][x]) 1 else 0

        var bits1 = 0
        var bits2 = 0
        for (i in 0..5) if (g(8, i) == 1) bits1 = bits1 or (1 shl i)
        if (g(8, 7) == 1) bits1 = bits1 or (1 shl 6)
        if (g(8, 8) == 1) bits1 = bits1 or (1 shl 7)
        if (g(7, 8) == 1) bits1 = bits1 or (1 shl 8)
        for (i in 9..14) if (g(14 - i, 8) == 1) bits1 = bits1 or (1 shl i)
        for (i in 0..7) if (g(size - 1 - i, 8) == 1) bits2 = bits2 or (1 shl i)
        for (i in 8..14) if (g(8, size - 15 + i) == 1) bits2 = bits2 or (1 shl i)
        var bestData = -1
        var bestDist = Int.MAX_VALUE
        for (data in 0 until 32) {
            val valid = formatBits(data)
            val d = min(
                Integer.bitCount(bits1 xor valid),
                Integer.bitCount(bits2 xor valid),
            )
            if (d < bestDist) {
                bestDist = d
                bestData = data
            }
        }
        if (bestData < 0 || bestDist > 3) return null
        return (bestData shr 3) to (bestData and 7)
    }

    // -- image binarization and finder detection -----------------------------

    private fun binarize(luma: ByteArray, w: Int, h: Int): BitMatrix {
        val hist = IntArray(256)
        val total = w * h
        for (i in 0 until total) hist[luma[i].toInt() and 0xFF]++
        var sum = 0L
        for (i in 0..255) sum += i.toLong() * hist[i]
        var sumB = 0L
        var wB = 0
        var maxVar = -1.0
        var threshold = 128
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += t.toLong() * hist[t]
            val mB = sumB.toDouble() / wB
            val mF = (sum - sumB).toDouble() / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > maxVar) {
                maxVar = between
                threshold = t
            }
        }
        val out = BitMatrix(w, h)
        for (i in 0 until total) out.dark[i] = (luma[i].toInt() and 0xFF) <= threshold
        return out
    }

    private fun findFinderPatterns(m: BitMatrix): List<Finder> {
        val result = ArrayList<Finder>()
        for (y in 0 until m.height) {
            // Run-length encode this row: colors and lengths.
            val colors = ArrayList<Boolean>()
            val lengths = ArrayList<Int>()
            val starts = ArrayList<Int>()
            var x = 0
            while (x < m.width) {
                val c = m[x, y]
                val start = x
                while (x < m.width && m[x, y] == c) x++
                colors.add(c)
                lengths.add(x - start)
                starts.add(start)
            }
            for (i in 0..colors.size - 5) {
                if (!colors[i]) continue
                val counts = intArrayOf(
                    lengths[i], lengths[i + 1], lengths[i + 2],
                    lengths[i + 3], lengths[i + 4],
                )
                if (!finderRatios(counts)) continue
                val total = counts.sum()
                val endX = starts[i + 4] + lengths[i + 4]
                val centerX = endX - counts[4] - counts[3] - counts[2] / 2.0
                val cx = centerX.roundToInt()
                if (cx < 0 || cx >= m.width) continue
                val centerY = crossCheckVertical(m, cx, y, total) ?: continue
                addCandidate(result, centerX, centerY, total / 7.0)
            }
        }
        return result
    }

    private fun finderRatios(c: IntArray): Boolean {
        val total = c.sum()
        if (total < 7) return false
        val module = total / 7.0
        val maxVar = module * 0.75
        return abs(module - c[0]) < maxVar &&
            abs(module - c[1]) < maxVar &&
            abs(3 * module - c[2]) < 3 * maxVar &&
            abs(module - c[3]) < maxVar &&
            abs(module - c[4]) < maxVar
    }

    private fun crossCheckVertical(
        m: BitMatrix,
        centerX: Int,
        startY: Int,
        originalTotal: Int,
    ): Double? {
        val counts = IntArray(5)
        val maxCount = originalTotal
        var y = startY
        while (y >= 0 && m[centerX, y]) {
            counts[2]++
            y--
        }
        while (y >= 0 && !m[centerX, y] && counts[1] <= maxCount) {
            counts[1]++
            y--
        }
        while (y >= 0 && m[centerX, y] && counts[0] <= maxCount) {
            counts[0]++
            y--
        }
        y = startY + 1
        while (y < m.height && m[centerX, y]) {
            counts[2]++
            y++
        }
        while (y < m.height && !m[centerX, y] && counts[3] <= maxCount) {
            counts[3]++
            y++
        }
        while (y < m.height && m[centerX, y] && counts[4] <= maxCount) {
            counts[4]++
            y++
        }
        val total = counts.sum()
        if (abs(total - originalTotal) > originalTotal * 0.4) return null
        if (!finderRatios(counts)) return null
        return y - counts[4] - counts[3] - counts[2] / 2.0
    }

    private fun addCandidate(list: MutableList<Finder>, x: Double, y: Double, module: Double) {
        for (f in list) {
            if (abs(f.x - x) <= f.module * 1.5 &&
                abs(f.y - y) <= f.module * 1.5 &&
                abs(f.module - module) <= f.module * 0.6
            ) {
                val n = f.count + 1.0
                f.x = (f.x * f.count + x) / n
                f.y = (f.y * f.count + y) / n
                f.module = (f.module * f.count + module) / n
                f.count++
                return
            }
        }
        list.add(Finder(x, y, module, 1))
    }

    private fun pickTriples(finders: List<Finder>, limit: Int): List<Triple> {
        val top = finders.sortedByDescending { it.count }.take(12)
        if (top.size < 3) return emptyList()
        val candidates = ArrayList<Pair<Double, Triple>>()
        for (i in 0 until top.size) {
            for (j in i + 1 until top.size) {
                for (k in j + 1 until top.size) {
                    val pts = arrayOf(top[i], top[j], top[k])
                    // Try each point as the right-angle corner (top-left finder).
                    for (corner in 0..2) {
                        val b = pts[corner]
                        val a = pts[(corner + 1) % 3]
                        val c = pts[(corner + 2) % 3]
                        val d1 = hypot(a.x - b.x, a.y - b.y)
                        val d2 = hypot(c.x - b.x, c.y - b.y)
                        val d3 = hypot(a.x - c.x, a.y - c.y)
                        if (min(d1, d2) < b.module * 10) continue
                        val maxM = max(b.module, max(a.module, c.module))
                        val minM = min(b.module, min(a.module, c.module))
                        if (maxM / minM > 1.8) continue
                        val cos = ((a.x - b.x) * (c.x - b.x) + (a.y - b.y) * (c.y - b.y)) / (d1 * d2)
                        val expected = sqrt(d1 * d1 + d2 * d2)
                        val score = abs(d1 - d2) / max(d1, d2) + abs(cos) + abs(d3 - expected) / d3
                        if (score > 0.45) continue
                        // Prefer bigger, cleaner triangles.
                        val rank = score - 0.00002 * min(d1, d2)
                        val cross = (a.x - b.x) * (c.y - b.y) - (a.y - b.y) * (c.x - b.x)
                        val triple = if (cross >= 0) {
                            Triple(b, a, c)
                        } else {
                            Triple(b, c, a)
                        }
                        candidates.add(rank to triple)
                    }
                }
            }
        }
        return candidates.sortedBy { it.first }.take(limit).map { it.second }
    }

    private fun findAlignment(
        m: BitMatrix,
        predX: Double,
        predY: Double,
        module: Double,
    ): Pair<Double, Double>? {
        val radius = max(2.0, module * 3.0)
        val step = max(1.0, module / 2.0)
        val d1 = module.roundToInt().coerceAtLeast(1)
        val d2 = (module * 2.0).roundToInt().coerceAtLeast(2)
        var bestX = predX
        var bestY = predY
        var bestScore = -1
        var y = predY - radius
        while (y <= predY + radius) {
            var x = predX - radius
            while (x <= predX + radius) {
                val ix = x.roundToInt()
                val iy = y.roundToInt()
                if (m[ix, iy]) {
                    var score = 0
                    for ((dx, dy) in CARDINAL) {
                        if (!m[ix + dx * d1, iy + dy * d1]) score++
                        if (m[ix + dx * d2, iy + dy * d2]) score++
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestX = ix.toDouble()
                        bestY = iy.toDouble()
                    }
                }
                x += step
            }
            y += step
        }
        if (bestScore < 6) return null
        // Return the center of the dark center module, not its first pixel.
        val ix = bestX.roundToInt()
        val iy = bestY.roundToInt()
        var left = ix
        while (m[left - 1, iy]) left--
        var right = ix
        while (m[right + 1, iy]) right++
        var top = iy
        while (m[ix, top - 1]) top--
        var bottom = iy
        while (m[ix, bottom + 1]) bottom++
        return ((left + right + 1) / 2.0) to ((top + bottom + 1) / 2.0)
    }

    private val CARDINAL = arrayOf(
        1 to 0, -1 to 0, 0 to 1, 0 to -1,
    )

    // -- perspective ---------------------------------------------------------

    private fun homography(src: Array<DoubleArray>, dst: Array<DoubleArray>): DoubleArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0..3) {
            val u = src[i][0]
            val v = src[i][1]
            val x = dst[i][0]
            val y = dst[i][1]
            a[2 * i] = doubleArrayOf(u, v, 1.0, 0.0, 0.0, 0.0, -u * x, -v * x, x)
            a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, u, v, 1.0, -u * y, -v * y, y)
        }
        for (col in 0 until 8) {
            var pivot = col
            for (r in col + 1 until 8) {
                if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
            }
            if (abs(a[pivot][col]) < 1e-12) return null
            val tmp = a[col]
            a[col] = a[pivot]
            a[pivot] = tmp
            val div = a[col][col]
            for (c in col..8) a[col][c] /= div
            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r][col]
                if (f != 0.0) for (c in col..8) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(8) { a[it][8] }
    }

    // -- Reed-Solomon over GF(256), primitive polynomial 0x11D -----------------

    private object ReedSolomon {
        private val exp = IntArray(512)
        private val log = IntArray(256)

        init {
            var x = 1
            for (i in 0 until 255) {
                exp[i] = x
                log[x] = i
                x = x shl 1
                if (x and 0x100 != 0) x = x xor 0x11D
            }
            for (i in 255 until 512) exp[i] = exp[i - 255]
        }

        private fun mul(a: Int, b: Int): Int =
            if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

        private fun inv(a: Int): Int = exp[255 - log[a]]

        private fun alpha(power: Int): Int {
            var p = power % 255
            if (p < 0) p += 255
            return exp[p]
        }

        private fun polyEvalHigh(poly: IntArray, x: Int): Int {
            var y = 0
            for (c in poly) y = mul(y, x) xor c
            return y
        }

        private fun polyEvalLow(coeffs: IntArray, x: Int): Int {
            var y = 0
            for (i in coeffs.indices.reversed()) y = mul(y, x) xor coeffs[i]
            return y
        }

        /**
         * Correct a block of codewords (data then EC, highest degree first).
         * Returns the corrected block or null if there are too many errors.
         */
        fun correct(msg: IntArray, ecLen: Int): IntArray? {
            val n = msg.size
            val synd = IntArray(ecLen)
            var clean = true
            for (i in 0 until ecLen) {
                synd[i] = polyEvalHigh(msg, alpha(i))
                if (synd[i] != 0) clean = false
            }
            if (clean) return msg
            // Berlekamp-Massey: find the error locator C(x) = 1 + C1 x + ...
            val c = IntArray(ecLen + 1)
            val bPoly = IntArray(ecLen + 1)
            c[0] = 1
            bPoly[0] = 1
            var l = 0
            var m = 1
            var b = 1
            for (step in 0 until ecLen) {
                var d = synd[step]
                for (i in 1..l) d = d xor mul(c[i], synd[step - i])
                if (d == 0) {
                    m++
                } else {
                    val t = c.copyOf()
                    val coef = mul(d, inv(b))
                    for (i in 0..ecLen - m) {
                        if (bPoly[i] != 0) c[i + m] = c[i + m] xor mul(coef, bPoly[i])
                    }
                    if (2 * l <= step) {
                        l = step + 1 - l
                        System.arraycopy(t, 0, bPoly, 0, bPoly.size)
                        b = d
                        m = 1
                    } else {
                        m++
                    }
                }
            }
            if (l == 0 || 2 * l > ecLen) return null
            val locator = c.copyOf(l + 1)
            val positions = ArrayList<Int>()
            for (deg in 0 until n) {
                // Coefficient msg[n-1-deg] has power X = alpha^deg.
                if (polyEvalLow(locator, inv(alpha(deg))) == 0) {
                    positions.add(deg)
                }
            }
            if (positions.size != l) return null
            // Omega(x) = S(x) * C(x) mod x^ecLen.
            val omega = IntArray(ecLen)
            for (i in 0 until ecLen) {
                if (synd[i] == 0) continue
                for (j in 0..l) {
                    if (i + j < ecLen) omega[i + j] = omega[i + j] xor mul(synd[i], c[j])
                }
            }
            // Formal derivative of C(x) over GF(2): odd terms only.
            val deriv = IntArray(ecLen)
            for (k in 1..l) {
                if (k % 2 == 1) deriv[k - 1] = c[k]
            }
            val out = msg.copyOf()
            for (deg in positions) {
                val x = alpha(deg)
                val xInv = inv(x)
                val omegaVal = polyEvalLow(omega, xInv)
                val derVal = polyEvalLow(deriv, xInv)
                if (derVal == 0) return null
                val e = mul(mul(omegaVal, x), inv(derVal))
                out[n - 1 - deg] = out[n - 1 - deg] xor e
            }
            // Verify: all syndromes must be zero again.
            for (i in 0 until ecLen) {
                if (polyEvalHigh(out, alpha(i)) != 0) return null
            }
            return out
        }
    }
}
