package com.dashcam.stitcher

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs

// ---- Novatek "freeGPS" reader (VIOFO, Vantrue, Azdome, Rove, Anker Roav, Kenwood, Transcend, ...) -----
//
// Novatek-chip dashcams write one small GPS block per second of video into the MP4. Each block starts
// like an MP4 box: [4-byte big-endian size]["freeGPS "], followed by a vendor-specific layout. Most
// files also carry an index box `moov/gps ` = [int32 version][int32 count] then count × [int32 offset,
// int32 size] (all big-endian) pointing at the blocks inside mdat.
//
// Sources (read, not copied):
//  - ExifTool, lib/Image/ExifTool/QuickTimeStream.pl: ProcessFreeGPS (layouts; numbered by its debug
//    "GPSType"), ParseTag 'gps ' (index box) and ScanMediaData (fallback scan of mdat).
//  - mapillary_tools/novatek_parser.py (PR #843): probes the blocks in ExifTool's order and decodes
//    GPSType 1, 3 and 15 natively; its tests build synthetic A129-style files the same way as ours.
//
// The layout is decided by probing the block in exactly ExifTool's order, because some patterns are
// loose and a later layout can match a block that really belongs to an earlier one. Layouts we
// recognise but don't decode (5-14, 18-20) are skipped, never mis-read as a later layout.
//
// Each fix carries the time of day, speed, heading and position. Positions follow ExifTool's per-layout
// rules: most layouts store NMEA-style DDMM.MMMM numbers (converted like ExifTool's ConvertLatLon, i.e.
// degrees = int(v/100) truncated toward zero, plus the rest / 60), signed by the N/S and E/W bytes;
// a few store decimal degrees. Out-of-range or non-finite positions become NaN.

private const val FREEGPS_KNOT_MPS = 0.514444
private const val FREEGPS_KMH_MPS = 1 / 3.6
private const val FREEGPS_MAX_MPS = 90.0          // ≈200 mph; faster is garbage (same as NMEA parser)
private const val FREEGPS_MIN_BLOCK = 82          // ExifTool ignores smaller blocks
private const val FREEGPS_MAX_BLOCK = 64 * 1024   // real blocks are 0x4000 or 0x8000 bytes
private const val FREEGPS_READ = 0x1000           // every layout is decided and decoded within this
private const val FREEGPS_MAX_BLOCKS = 2000       // ~33 min at 1 Hz; clips are 1-5 min
private const val FREEGPS_MAX_BOXES = 10_000
private const val FREEGPS_ALIGN = 0x8000L         // ExifTool: blocks sit on absolute 0x8000 boundaries
private const val FREEGPS_SCAN_GIVE_UP = 20_000_000L // ExifTool: first block is within 20 MB of mdat

private val FREEGPS_SIG = "freeGPS ".toByteArray(Charsets.ISO_8859_1)

/** GPS fixes embedded in a Novatek-style MP4, in file order. Never throws; empty list if none/unreadable. */
internal fun readFreeGps(channel: FileChannel): List<NmeaFix> = try {
    readFreeGpsFrom(ChannelSource(channel))
} catch (e: Exception) {
    emptyList()
}

// ---- I/O: positional reads only, never the whole file -------------------------------------------------

private interface GpsSource {
    val size: Long
    /** Reads up to [len] bytes at [pos]; returns the bytes actually read (fewer at end of file). */
    fun read(pos: Long, len: Int): ByteArray
}

private class ChannelSource(private val ch: FileChannel) : GpsSource {
    override val size: Long = ch.size()
    override fun read(pos: Long, len: Int): ByteArray {
        if (pos < 0 || pos >= size || len <= 0) return ByteArray(0)
        val n = minOf(len.toLong(), size - pos).toInt()
        val buf = ByteBuffer.allocate(n)
        var p = pos
        while (buf.hasRemaining()) {
            val r = ch.read(buf, p) // positional: doesn't move the channel's own position
            if (r <= 0) break
            p += r
        }
        return buf.array().copyOf(buf.position())
    }
}

private class BytesSource(private val bytes: ByteArray) : GpsSource {
    override val size: Long = bytes.size.toLong()
    override fun read(pos: Long, len: Int): ByteArray {
        if (pos < 0 || pos >= size || len <= 0) return ByteArray(0)
        return bytes.copyOfRange(pos.toInt(), minOf(size, pos + len).toInt())
    }
}

private class Mp4Box(val type: String, val start: Long, val payload: Long, val end: Long)

/** The boxes between [from] and [to]; stops at the first malformed header. */
private fun listBoxes(src: GpsSource, from: Long, to: Long): List<Mp4Box> {
    val out = ArrayList<Mp4Box>()
    var pos = from
    while (pos + 8 <= to && out.size < FREEGPS_MAX_BOXES) {
        val h = src.read(pos, 16)
        if (h.size < 8) break
        val bb = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN)
        var size = bb.getInt(0).toLong() and 0xFFFFFFFFL
        val type = String(h, 4, 4, Charsets.ISO_8859_1)
        var header = 8L
        when (size) {
            1L -> {
                if (h.size < 16) break
                size = bb.getLong(8)
                header = 16L
            }
            0L -> size = to - pos // box runs to the end of its parent / the file
        }
        if (size < header || pos + size > to) {
            // Truncated last box (e.g. a recording cut by power loss): keep what is inside the file.
            if (size >= header && pos + header <= to) out += Mp4Box(type, pos, pos + header, to)
            break
        }
        out += Mp4Box(type, pos, pos + header, pos + size)
        pos += size
    }
    return out
}

private fun hasSignature(block: ByteArray): Boolean {
    if (block.size < 12) return false
    for (i in 0 until 8) if (block[4 + i] != FREEGPS_SIG[i]) return false
    return true
}

// ---- Locating the blocks ----------------------------------------------------------------------------

private fun readFreeGpsFrom(src: GpsSource): List<NmeaFix> {
    val top = listBoxes(src, 0, src.size)
    if (top.isEmpty()) return emptyList()

    // 1) moov/"gps " index (VIOFO, Vantrue, Rove, Azdome, ...). ExifTool only trusts the one in moov:
    //    some files have another "gps " box holding a track log without offsets.
    val moov = top.firstOrNull { it.type == "moov" }
    val indexed = moov?.let { m ->
        val gps = listBoxes(src, m.payload, m.end).firstOrNull { it.type == "gps " } ?: return@let null
        val maxLen = 8 + FREEGPS_MAX_BLOCKS * 8
        val data = src.read(gps.payload, minOf(gps.end - gps.payload, maxLen.toLong()).toInt())
        parseGpsIndex(data)
    }.orEmpty()
    val fromIndex = decodeBlocks(src, indexed)
    if (fromIndex.blocks > 0) return fromIndex.fixes

    // 2) No usable index: do what ExifTool's ScanMediaData does, cheaply.
    return decodeBlocks(src, scanForBlocks(src, top)).fixes
}

/** The (offset, size) pairs of a "gps " box payload. The count is limited by the box size, as in ExifTool. */
private fun parseGpsIndex(data: ByteArray): List<Pair<Long, Long>> {
    if (data.size <= 8) return emptyList()
    val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
    val declared = bb.getInt(4).toLong() and 0xFFFFFFFFL
    val count = minOf(declared, ((data.size - 8) / 8).toLong(), FREEGPS_MAX_BLOCKS.toLong()).toInt()
    return (0 until count).map { i ->
        (bb.getInt(8 + i * 8).toLong() and 0xFFFFFFFFL) to (bb.getInt(12 + i * 8).toLong() and 0xFFFFFFFFL)
    }
}

/**
 * Fallback when there is no moov/"gps " index (some INNOV / XGODY-style files): top-level `free`
 * boxes that are freeGPS blocks, plus a probe of every absolute 0x8000-byte boundary inside mdat.
 * ExifTool scans every byte of mdat; it notes that all its samples had the blocks on 0x8000 boundaries,
 * so we only look there (a 300 MB clip = ~9 600 reads of 12 bytes). Like ExifTool we give up when no
 * block turns up in the first 20 MB of an mdat.
 */
private fun scanForBlocks(src: GpsSource, top: List<Mp4Box>): List<Pair<Long, Long>> {
    val found = sortedMapOf<Long, Long>()
    for (box in top) {
        if (found.size >= FREEGPS_MAX_BLOCKS) break
        when (box.type) {
            "free" -> {
                val h = src.read(box.start, 12)
                if (hasSignature(h)) found[box.start] = box.end - box.start
            }
            "mdat" -> {
                var pos = (box.payload + FREEGPS_ALIGN - 1) / FREEGPS_ALIGN * FREEGPS_ALIGN
                var any = false
                while (pos + 12 <= box.end && found.size < FREEGPS_MAX_BLOCKS) {
                    if (!any && pos - box.payload > FREEGPS_SCAN_GIVE_UP) break
                    val h = src.read(pos, 12)
                    // ExifTool's pattern: /\0..\0freeGPS /
                    if (hasSignature(h) && h[0].toInt() == 0 && h[3].toInt() == 0) {
                        val size = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN).getInt(0).toLong() and 0xFFFFFFFFL
                        found[pos] = size
                        any = true
                    }
                    pos += FREEGPS_ALIGN
                }
            }
        }
    }
    return found.entries.map { it.key to it.value }
}

private class Decoded(val blocks: Int, val fixes: List<NmeaFix>)

/** Reads and decodes the blocks in order; [Decoded.blocks] counts blocks with a valid signature. */
private fun decodeBlocks(src: GpsSource, index: List<Pair<Long, Long>>): Decoded {
    val fixes = ArrayList<NmeaFix>()
    var blocks = 0
    for ((offset, size) in index.take(FREEGPS_MAX_BLOCKS)) {
        if (offset < 0 || size < FREEGPS_MIN_BLOCK || size > FREEGPS_MAX_BLOCK) continue
        if (offset + size > src.size) continue
        val block = src.read(offset, minOf(size, FREEGPS_READ.toLong()).toInt())
        if (block.size < FREEGPS_MIN_BLOCK || !hasSignature(block)) continue
        blocks++
        val fix = decodeFreeGpsBlock(block) ?: continue
        // Without a new fix, the camera may repeat the last one (mapillary_tools).
        val last = fixes.lastOrNull()
        if (last != null && last.utcMs == fix.utcMs && last.mps == fix.mps && sameD(last.course, fix.course) &&
            sameD(last.lat, fix.lat) && sameD(last.lon, fix.lon)
        ) continue
        fixes += fix
    }
    return Decoded(blocks, fixes)
}

// ---- Decoding one block ----------------------------------------------------------------------------

private val TYPE1_KEY = byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0xf2.toByte(), 0xe1.toByte(), 0xf0.toByte(), 0xee.toByte(), 0x54, 0x54)
private val DOTALL = setOf(RegexOption.DOT_MATCHES_ALL)
private val TYPE1_GPS = Regex("""^.{8}(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2}).(.{15})([NS])(\d{8})([EW])(\d{9})(\d{8})?""", DOTALL)
private val TYPE1_EEEKIT_SPEED = Regex("""^.{57}([-+]\d{4})(\d{3})""", DOTALL)
private val TYPE2 = Regex("""^.{52}\d{14}""", DOTALL)
private val TYPE2_RMC = Regex("""\$[A-Z]{2}RMC,[^\r\n\u0000]*""")
private val TYPE3 = Regex("""^(.{37}|.{85})\x00\x00\x00A([NS])([EW])\x00""", DOTALL)
private val TYPE3_BASE64 = Regex("""^[A-Za-z0-9+/]{8,20}={0,2}\x00*$""")
private val TYPE3_DECIMAL = Regex("""^\d{1,5}\.\d+\x00*$""")
private val TYPE4_LAT = Regex("""^\d{1,4}\.\d+$""")
private val TYPE4_LON = Regex("""^\d{1,5}\.\d+$""")
private val TYPE5 = Regex("""^(.{16}|.{48}|.{80}|.{116})LIGOGPSINFO\x00""", DOTALL)
private val TYPE6 = Regex("""^.{60}A\x00{3}.{4}[NS]\x00{3}.{4}[EW]\x00{3}""", DOTALL)
private val TYPE7 = Regex("""^.{60}4W`b\]S<""", DOTALL)
private val TYPE8 = Regex("""^.{64}[\x01-\x0c]\x00{3}[\x01-\x1f]\x00{3}A[NS][EW]\x00{5}""", DOTALL)
private val TYPE9 = Regex("""^.{12}\xac\x00\x00\x00.{116}""", DOTALL)
private val TYPE10 = Regex("""^.{64}A[NS][EW]\x00""", DOTALL)
private val TYPE12 = Regex("""^.{60}A\x00.{10}[NS]\x00.{14}[EW]\x00""", DOTALL)
private val TYPE13 = Regex("""^.{16}A[NS][EW]\x00""", DOTALL)
private val TYPE14 = Regex("""^.{20}[\x00-\x18][\x00-\x3b]{2}[\x00-\x09]A[NS][EW]""", DOTALL)
private val TYPE15 = Regex("""^.{28}A.{11}([NS]).{15}([EW])""", DOTALL)
private val TYPE16_17 = Regex("""^.{72}A[NS][EW]\x00""", DOTALL)
private val TYPE18 = Regex("""^.{23}\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2} [N|S]""", DOTALL)
private val TYPE19 = Regex("""^[^\n]{30}A[^\n]{20}VV""") // no /s in ExifTool: '.' excludes only \n

/** E-ACE "luckychip" keys tried by ExifTool: the first, then the second with '#' = 'a', 'b', ... */
private val LUCKY_KEYS: List<String> =
    listOf("luckychip gps") + ('a' until 'a' + 19).map { "customer ## gps".replace('#', it) }

/** One block → a valid fix, or null (no fix, unsupported layout, implausible values). */
private fun decodeFreeGpsBlock(b: ByteArray): NmeaFix? {
    val s = String(b, Charsets.ISO_8859_1) // 1 char per byte, so regex offsets are byte offsets
    val le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    // GPSType 1 - XOR-0xAA encrypted text. Azdome GS63H, EEEkit (mapillary_tools decodes it natively).
    // No status byte: a block counts as a fix when the lat/lon digits are present.
    // Position: 8 digits lat, 9 digits lon, each DDMM.MMMM × 1e4, with N/S and E/W letters.
    if (b.size >= 26 && (0 until 8).all { b[18 + it] == TYPE1_KEY[it] }) {
        val n = minOf(b.size - 18, 0x101)
        val dec = String(ByteArray(n) { (b[18 + it].toInt() xor 0xAA).toByte() }, Charsets.ISO_8859_1)
        val m = TYPE1_GPS.find(dec) ?: return null
        val g = m.groupValues
        val kmh = g[12].takeIf { it.isNotEmpty() }?.toDoubleOrNull()          // Azdome: 8 digits, km/h
            ?: TYPE1_EEEKIT_SPEED.find(dec)?.groupValues?.get(2)?.toDoubleOrNull() // EEEkit: 3 digits, km/h
            ?: return null
        val lat = ddmm(g[9].toDouble() / 1e4, g[8], 'S')
        val lon = ddmm(g[11].toDouble() / 1e4, g[10], 'W')
        // Groups: 1-6 = YYYY MM DD hh mm ss (UTC, as ExifTool reads it).
        return makeFix(g[4].toInt(), g[5].toInt(), g[6].toInt(), g[2].toInt(), kmh * FREEGPS_KMH_MPS, Double.NaN, lat, lon)
    }

    // GPSType 2 - an NMEA RMC sentence inside the block. Nextbase 512GW. Reuses the app's NMEA parser,
    // which also decodes the DDMM.MMMM position.
    if (TYPE2.containsMatchIn(s)) {
        val rmc = TYPE2_RMC.find(s)?.value ?: return null
        val fix = parseNmea(sequenceOf(rmc)).rmc.firstOrNull() ?: return null
        if (fix.mps !in 0.0..FREEGPS_MAX_MPS) return null
        val (lat, lon) = checkedPosition(fix.lat, fix.lon)
        return fix.copy(lat = lat, lon = lon)
    }

    // GPSType 3 / 4 - int32 LE h,m,s,Y-2000,M,D at 16; "A" N/S E/W at 0x28.
    TYPE3.find(s)?.let { m ->
        // Kenwood DRV-A510W has a 48-byte longer header; everything else is the same.
        val d = if (m.groupValues[1].length == 85) b.copyOfRange(48, b.size) else b
        val latRef = m.groupValues[2]
        val lonRef = m.groupValues[3]
        val dl = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (d.size < 0x3C) return null
        val hr = dl.getInt(16); val min = dl.getInt(20); val sec = dl.getInt(24)
        val yr = dl.getInt(28); val mon = dl.getInt(32)
        if (isType3Binary(d)) {
            // GPSType 3 - float32 lat, lon (DDMM.MMMM), speed (knots), track at 0x2C..0x38.
            // VIOFO A119 v3, A129 (Plus/Duo/Pro), A139, A229; Anker Roav C1 Pro; Kenwood.
            // Kenwood sometimes stores the absolute year with LOCAL time; ExifTool converts with the
            // PC's time zone and mapillary_tools gives up. We can't know the zone, so drop those.
            if (yr >= 2000) return null
            val lat = ddmm(dl.getFloat(0x2C).toDouble(), latRef, 'S')
            val lon = ddmm(dl.getFloat(0x30).toDouble(), lonRef, 'W')
            return makeFix(hr, min, sec, mon, dl.getFloat(0x34) * FREEGPS_KNOT_MPS, dl.getFloat(0x38).toDouble(), lat, lon)
        }
        // GPSType 4 - E-ACE B44: lat/lon as 20-byte DDMM.MMMM strings at 0x2C/0x40, either plain decimal
        // or base64 of the text encrypted with a "luckychip" RC4 key; float32 speed (knots), track at
        // 0x54/0x58.
        if (d.size < 0x5C) return null
        var lat = Double.NaN
        var lon = Double.NaN
        val lt = String(d, 0x2C, 20, Charsets.ISO_8859_1).trimEnd('\u0000')
        val ln = String(d, 0x40, 20, Charsets.ISO_8859_1).trimEnd('\u0000')
        if (TYPE3_DECIMAL.matches(lt) && TYPE3_DECIMAL.matches(ln)) {
            lat = ddmm(lt.toDouble(), latRef, 'S')
            lon = ddmm(ln.toDouble(), lonRef, 'W')
        } else {
            val ltRaw = decodeBase64(lt)
            val lnRaw = decodeBase64(ln)
            if (ltRaw != null && lnRaw != null) for (key in LUCKY_KEYS) {
                val a = decryptLucky(ltRaw, key)
                if (!TYPE4_LAT.matches(a)) continue
                val o = decryptLucky(lnRaw, key)
                if (!TYPE4_LON.matches(o)) continue
                lat = ddmm(a.toDouble(), latRef, 'S')
                lon = ddmm(o.toDouble(), lonRef, 'W')
                break
            }
        }
        return makeFix(hr, min, sec, mon, dl.getFloat(0x54) * FREEGPS_KNOT_MPS, dl.getFloat(0x58).toDouble(), lat, lon)
    }

    // GPSType 5-14: other vendors' layouts (iiway, Akaso, Nextbase binary, ATC, ...). Recognised so they
    // aren't mistaken for a later layout, but not decoded.
    TYPE5.find(s)?.let { m -> if (b.size >= m.groupValues[1].length + 0x84) return null }
    if (TYPE6.containsMatchIn(s)) return null
    if (TYPE7.containsMatchIn(s) && b.size >= 140) return null
    if (TYPE8.containsMatchIn(s)) return null
    if (TYPE9.containsMatchIn(s)) return null
    if (TYPE10.containsMatchIn(s)) return null
    if (b.size >= 0x48 && s.substring(0x45, 0x48) == "ATC") return null
    if (TYPE12.containsMatchIn(s) && b.size >= 0x88) return null
    if (TYPE13.containsMatchIn(s)) return null
    if (TYPE14.containsMatchIn(s)) return null

    // GPSType 15 - int32 h,m,s at 16, "A" at 28, float64 lat (DDMM.MMMM, abs) at 32 with N/S at 40,
    // lon at 48 with E/W at 56, speed (knots) 64, track 72, int32 Y,M,D at 80.
    // Vantrue N4, Rove R2-4K Pro (mapillary_tools decodes it natively).
    TYPE15.find(s)?.let { m ->
        if (b.size < 92) return null
        val lat = ddmm(abs(le.getDouble(32)), m.groupValues[1], 'S')
        val lon = ddmm(abs(le.getDouble(48)), m.groupValues[2], 'W')
        return makeFix(le.getInt(16), le.getInt(20), le.getInt(24), le.getInt(84),
            le.getDouble(64) * FREEGPS_KNOT_MPS, le.getDouble(72), lat, lon)
    }

    // GPSType 16 / 17 - the Type 3 record 32 bytes later: int32 h,m,s,Y,M,D at 0x30, "A" N/S E/W at
    // 0x48, lat/lon/speed/track at 0x4C..0x58. VIOFO A119S (older A119 firmware), Rexing V1-4K, Transcend.
    if (TYPE16_17.containsMatchIn(s)) {
        if (b.size < 0x5C) return null
        val hr = le.getInt(0x30); val min = le.getInt(0x34); val sec = le.getInt(0x38); val mon = le.getInt(0x40)
        val latRef = (b[0x49].toInt() and 0xFF).toChar().toString()
        val lonRef = (b[0x4A].toInt() and 0xFF).toChar().toString()
        if (s.substring(16, 19) == "IQS") {
            // 16: IQS variant - int32 lat/lon in decimal degrees × 1e7 (abs), speed in m/s × 100, no track.
            val lat = signed(abs(le.getInt(0x4C) / 1e7), latRef, 'S')
            val lon = signed(abs(le.getInt(0x50) / 1e7), lonRef, 'W')
            return makeFix(hr, min, sec, mon, le.getInt(0x54) / 100.0, Double.NaN, lat, lon)
        }
        var lat = le.getFloat(0x4C).toDouble()
        var lon = le.getFloat(0x50).toDouble()
        val speed = le.getFloat(0x54).toDouble()
        // 17c: Transcend Drive Body Camera 70 stores decimal degrees and km/h (ExifTool's test).
        // (17b, Rexing V1-4K, scales lat/lon; ExifTool recognises it by a KodakVersion tag we don't read,
        // so a Rexing position would come out wrong. Its speed is fine.)
        val decimal = le.getInt(0) == 0x400000 && abs(lat) <= 90 && abs(lon) <= 180
        val mps = if (decimal) speed * FREEGPS_KMH_MPS else speed * FREEGPS_KNOT_MPS
        if (b.size >= 0xB0) {
            // Transcend Driver Pro 230 also stores lat/lon as float64 at 0x70/0x80: use those if they agree.
            val lat2 = le.getDouble(0x70)
            val lon2 = le.getDouble(0x80)
            if (abs(lat2 - lat) < 0.001 && abs(lon2 - lon) < 0.001) { lat = lat2; lon = lon2 }
        }
        val latDeg = if (decimal) signed(lat, latRef, 'S') else ddmm(lat, latRef, 'S')
        val lonDeg = if (decimal) signed(lon, lonRef, 'W') else ddmm(lon, lonRef, 'W')
        return makeFix(hr, min, sec, mon, mps, le.getFloat(0x58).toDouble(), latDeg, lonDeg)
    }

    // GPSType 18, 19, 20 (other text / Nextbase records): not decoded.
    return null
}

/** Type 3 has float lat/lon at 0x2C/0x40; type 4 (E-ACE B44) has decimal or base64 strings there. */
private fun isType3Binary(d: ByteArray): Boolean {
    if (d.size < 0x78) return true
    val lat = String(d, 0x2C, 20, Charsets.ISO_8859_1)
    val lon = String(d, 0x40, 20, Charsets.ISO_8859_1)
    val base64 = TYPE3_BASE64.matches(lat) && TYPE3_BASE64.matches(lon)
    val decimal = TYPE3_DECIMAL.matches(lat) && TYPE3_DECIMAL.matches(lon)
    return !base64 && !decimal
}

/** DDMM.MMMM → signed decimal degrees, as ExifTool's ConvertLatLon (int() truncates toward zero). */
private fun ddmm(v: Double, ref: String, neg: Char): Double {
    if (!v.isFinite()) return Double.NaN
    val deg = (v / 100).toLong().toDouble()
    return signed(deg + (v - deg * 100) / 60, ref, neg)
}

private fun signed(v: Double, ref: String, neg: Char): Double = if (ref.firstOrNull() == neg) -v else v

private fun sameD(a: Double, b: Double): Boolean = a == b || (a.isNaN() && b.isNaN())

/** Both NaN unless both are finite and in range. */
private fun checkedPosition(lat: Double, lon: Double): Pair<Double, Double> =
    if (lat.isFinite() && lon.isFinite() && abs(lat) <= 90 && abs(lon) <= 180) lat to lon
    else Double.NaN to Double.NaN

private fun decodeBase64(text: String): ByteArray? = try {
    java.util.Base64.getDecoder().decode(text)
} catch (e: IllegalArgumentException) {
    null
}

/** ExifTool's DecryptLucky: RC4 with the given key. */
private fun decryptLucky(data: ByteArray, key: String): String {
    val enc = IntArray(256) { it }
    var j = 0
    for (i in 0 until 256) {
        j = (j + enc[i] + key[i % key.length].code) and 0xFF
        val t = enc[i]; enc[i] = enc[j]; enc[j] = t
    }
    j = 0
    var k = 0
    val out = ByteArray(data.size)
    for (i in data.indices) {
        j = (j + 1) and 0xFF
        k = (k + enc[j]) and 0xFF
        val t = enc[j]; enc[j] = enc[k]; enc[k] = t
        out[i] = (data[i].toInt() xor enc[(enc[j] + enc[k]) and 0xFF]).toByte()
    }
    return String(out, Charsets.ISO_8859_1)
}

/** Validates and builds a fix (ExifTool drops blocks with a month outside 1..12). */
private fun makeFix(
    hr: Int, min: Int, sec: Int, mon: Int, mps: Double, course: Double,
    lat: Double = Double.NaN, lon: Double = Double.NaN,
): NmeaFix? {
    if (hr !in 0..23 || min !in 0..59 || sec !in 0..59 || mon !in 1..12) return null
    if (!mps.isFinite() || mps < 0 || mps > FREEGPS_MAX_MPS) return null
    val c = when {
        !course.isFinite() -> Double.NaN
        course < 0 && course >= -360 -> course + 360 // some cameras write -180..180
        course in 0.0..360.0 -> course
        else -> Double.NaN
    }
    val (la, lo) = checkedPosition(lat, lon)
    return NmeaFix(hr * 3_600_000L + min * 60_000L + sec * 1000L, mps, c, la, lo)
}

// ---- Self-test ------------------------------------------------------------------------------------

/** Builds a synthetic freeGPS block, parses it back and checks the values; null if OK, else a description. */
internal fun selfTestFreeGps(): String? {
    // All positions here are made up.
    fun block(size: Int = 0x100, fill: (ByteBuffer) -> Unit): ByteArray {
        val bb = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0, size)
        FREEGPS_SIG.forEachIndexed { i, c -> bb.put(4 + i, c) }
        bb.order(ByteOrder.LITTLE_ENDIAN)
        fill(bb)
        return bb.array()
    }
    fun ascii(bb: ByteBuffer, at: Int, text: String) = text.forEachIndexed { i, c -> bb.put(at + i, c.code.toByte()) }
    // VIOFO A129/A139 (GPSType 3): 4807.5 N, 01131.25 E.
    fun type3(h: Int, m: Int, sec: Int, status: Char, knots: Float, track: Float, year: Int = 26) = block { bb ->
        listOf(h, m, sec, year, 12, 27).forEachIndexed { i, v -> bb.putInt(16 + i * 4, v) }
        ascii(bb, 0x28, "${status}NE")
        bb.putFloat(0x2C, 4807.5f); bb.putFloat(0x30, 1131.25f); bb.putFloat(0x34, knots); bb.putFloat(0x38, track)
    }
    // Vantrue N4 / Rove (GPSType 15): 4721.35 N, 00830.8 W.
    val type15 = block { bb ->
        listOf(13, 22, 30).forEachIndexed { i, v -> bb.putInt(16 + i * 4, v) }
        ascii(bb, 28, "A"); bb.putDouble(32, 4721.35); ascii(bb, 40, "N")
        bb.putDouble(48, 830.8); ascii(bb, 56, "W")
        bb.putDouble(64, 22.519); bb.putDouble(72, 199.88)
        listOf(22, 12, 14).forEachIndexed { i, v -> bb.putInt(80 + i * 4, v) }
    }
    // Azdome GS63H (GPSType 1): text XOR 0xAA from byte 18, speed 7 km/h, 4046.4350 N 00704.0308 W.
    val type1 = block { bb ->
        bb.put(12, 5); bb.put(13, 1); bb.put(16, 1); bb.put(17, 3)
        val plain = "\u0000\u0000XKZD\u00fe\u00fe20180924224928\u000c5567GP   \u0000\u0000\u0000\u0000\u0000\u0003" +
            "N40464350W00704030800000007"
        val bytes = plain.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until 0x100 - 18) bb.put(18 + i, ((if (i < bytes.size) bytes[i].toInt() else 0) xor 0xAA).toByte())
    }
    // VIOFO A119S (GPSType 17): 3352.5 S, 15112.5 E.
    val type17 = block { bb ->
        listOf(16, 45, 20, 17, 12, 31).forEachIndexed { i, v -> bb.putInt(0x30 + i * 4, v) }
        ascii(bb, 0x48, "ASE")
        bb.putFloat(0x4C, 3352.5f); bb.putFloat(0x50, 15112.5f); bb.putFloat(0x54, 7.52f); bb.putFloat(0x58, 330.7f)
    }
    // Transcend (GPSType 17c): decimal degrees, km/h, plus more precise float64 copies at 0x70/0x80.
    val type17c = block(0x4000) { bb ->
        listOf(16, 45, 21, 2025, 5, 16).forEachIndexed { i, v -> bb.putInt(0x30 + i * 4, v) }
        ascii(bb, 0x48, "ASE")
        bb.putFloat(0x4C, 33.875f); bb.putFloat(0x50, 151.208f); bb.putFloat(0x54, 50f); bb.putFloat(0x58, 10f)
        bb.putDouble(0x70, 33.87512345); bb.putDouble(0x80, 151.2081234)
    }
    // IQS (GPSType 16): decimal degrees × 1e7, speed m/s × 100.
    val type16 = block { bb ->
        ascii(bb, 16, "IQS_A7_20150417")
        listOf(16, 45, 22, 17, 3, 29).forEachIndexed { i, v -> bb.putInt(0x30 + i * 4, v) }
        ascii(bb, 0x48, "ANW")
        bb.putInt(0x4C, 481_234_567); bb.putInt(0x50, 115_000_000); bb.putInt(0x54, 1234)
    }
    // Nextbase 512GW (GPSType 2): RMC text, 4807.5 N, 01131.25 E, 10 knots.
    val type2 = block(0x200) { bb -> // (the mdat scan, like ExifTool, expects sizes that are multiples of 256)
        ascii(bb, 0x34, "20181229100959")
        val body = "GPRMC,100959.000,A,4807.5000,N,01131.2500,E,10.0,45.0,291218,,,A"
        val sum = body.fold(0) { a, c -> a xor c.code }
        ascii(bb, 0x51, "$" + body + "*" + "%02X".format(sum) + "\r\n")
    }
    // E-ACE B44 (GPSType 4): plain decimal strings, then base64 of RC4-encrypted strings.
    fun type4(sec: Int, lat: String, lon: String) = block { bb ->
        listOf(8, 34, sec, 24, 8, 16).forEachIndexed { i, v -> bb.putInt(16 + i * 4, v) }
        ascii(bb, 0x28, "ANE"); ascii(bb, 0x2C, lat); ascii(bb, 0x40, lon)
        bb.putFloat(0x54, 21.5f); bb.putFloat(0x58, 156.2f)
    }
    fun lucky(text: String, key: String) = java.util.Base64.getEncoder()
        .encodeToString(decryptLucky(text.toByteArray(Charsets.ISO_8859_1), key).toByteArray(Charsets.ISO_8859_1))
    val type4plain = type4(1, "5130.1234", "00010.5000")
    val type4enc = type4(2, lucky("5130.1234", "customer cc gps"), lucky("00010.5000", "customer cc gps"))

    val blocks = listOf(
        type3(12, 34, 55, 'V', 0f, 0f),           // no fix yet: skipped
        type3(12, 34, 56, 'A', 20f, 123.5f),
        type3(12, 34, 56, 'A', 20f, 123.5f),      // camera repeated the fix: skipped
        type3(12, 34, 57, 'A', 200f, 0f),         // 103 m/s: implausible, skipped
        type3(12, 34, 58, 'A', 10f, -90f, 2026),  // Kenwood local time: skipped
        type3(12, 34, 59, 'A', 0f, 0f),           // standing still: kept
        type15, type1, type17, type17c, type16, type2, type4plain, type4enc,
    )
    fun t(h: Int, m: Int, sec: Int) = (h * 3600 + m * 60 + sec) * 1000L
    val want = listOf(
        NmeaFix(t(12, 34, 56), 20 * FREEGPS_KNOT_MPS, 123.5, 48.125, 11 + 31.25 / 60),
        NmeaFix(t(12, 34, 59), 0.0, 0.0, 48.125, 11 + 31.25 / 60),
        NmeaFix(t(13, 22, 30), 22.519 * FREEGPS_KNOT_MPS, 199.88, 47 + 21.35 / 60, -(8 + 30.8 / 60)),
        NmeaFix(t(22, 49, 28), 7 / 3.6, Double.NaN, 40 + 46.435 / 60, -(7 + 4.0308 / 60)),
        NmeaFix(t(16, 45, 20), 7.52 * FREEGPS_KNOT_MPS, 330.7, -(33 + 52.5 / 60), 151 + 12.5 / 60),
        NmeaFix(t(16, 45, 21), 50 / 3.6, 10.0, -33.87512345, 151.2081234),
        NmeaFix(t(16, 45, 22), 12.34, Double.NaN, 48.1234567, -11.5),
        NmeaFix(t(10, 9, 59), 10 * 0.514444, 45.0, 48.125, 11 + 31.25 / 60),
        NmeaFix(t(8, 34, 1), 21.5 * FREEGPS_KNOT_MPS, 156.2, 51 + 30.1234 / 60, 10.5 / 60),
        NmeaFix(t(8, 34, 2), 21.5 * FREEGPS_KNOT_MPS, 156.2, 51 + 30.1234 / 60, 10.5 / 60),
    )

    fun box(type: String, payload: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(8 + payload.size); bb.put(type.toByteArray(Charsets.ISO_8859_1)); bb.put(payload)
        return bb.array()
    }
    fun close(a: Double, b: Double, tol: Double) = if (b.isNaN()) a.isNaN() else abs(a - b) < tol
    fun same(got: List<NmeaFix>): String? {
        if (got.size != want.size) return "got ${got.size} fixes, want ${want.size}: $got"
        for ((g, w) in got.zip(want)) {
            if (g.utcMs != w.utcMs || abs(g.mps - w.mps) > 1e-4 || !close(g.course, w.course, 0.01) ||
                !close(g.lat, w.lat, 1e-6) || !close(g.lon, w.lon, 1e-6)
            ) return "got $g, want $w"
        }
        return null
    }

    // A) VIOFO-style file: ftyp, mdat holding the blocks, moov with the "gps " index. Plus two bad
    //    index entries (past the end of the file; pointing at non-GPS data) that must be ignored.
    val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isomiso2mp41".toByteArray(Charsets.ISO_8859_1))
    val mdatPayload = blocks.fold(ByteArray(0)) { acc, x -> acc + x }
    val mdatStart = ftyp.size + 8L
    val index = ByteBuffer.allocate(8 + (blocks.size + 2) * 8).order(ByteOrder.BIG_ENDIAN)
    index.putInt(0x101).putInt(blocks.size + 2)
    var off = mdatStart
    for (x in blocks) { index.putInt(off.toInt()).putInt(x.size); off += x.size }
    index.putInt(0x7FFF_0000).putInt(0x100) // past EOF
    index.putInt(0).putInt(0x100)           // the ftyp box: no signature
    val mvhd = box("mvhd", ByteArray(100))
    val fileA = ftyp + box("mdat", mdatPayload) + box("moov", mvhd + box("gps ", index.array()))
    same(readFreeGpsFrom(BytesSource(fileA)))?.let { return "gps index: $it" }

    // B) No index: blocks on 0x8000 boundaries inside mdat (ExifTool's brute-force scan case).
    val slot = FREEGPS_ALIGN.toInt()
    val mdatB = ByteArray(slot * (blocks.size + 1) - (ftyp.size + 8))
    blocks.forEachIndexed { i, x -> x.copyInto(mdatB, slot * (i + 1) - (ftyp.size + 8)) }
    val fileB = ftyp + box("mdat", mdatB) + box("moov", mvhd)
    same(readFreeGpsFrom(BytesSource(fileB)))?.let { return "mdat scan: $it" }

    // C) No index: blocks as top-level `free` boxes after moov.
    val fileC = ftyp + box("mdat", ByteArray(64)) + box("moov", mvhd) + blocks.fold(ByteArray(0)) { a, x -> a + x }
    same(readFreeGpsFrom(BytesSource(fileC)))?.let { return "free boxes: $it" }

    // D) Garbage and truncated files must give nothing and not throw.
    for (junk in listOf(ByteArray(0), ByteArray(7), "garbage garbage garbage".toByteArray(), fileA.copyOf(fileA.size - 40))) {
        val got = try { readFreeGpsFrom(BytesSource(junk)) } catch (e: Exception) { return "threw on junk: $e" }
        if (junk.size < 64 && got.isNotEmpty()) return "fixes from junk: $got"
    }
    return null
}
