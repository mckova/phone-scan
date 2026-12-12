package il.spacescan.core

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Tagging DURING the recording (May, 2026-12-11: "as much as possible tagged while recording").
 * Background sound is kept raw and is data, so it is labelled, not removed: street, AC, fridge,
 * neighbours, speech, sirens, doors... A tag is a time span (not a point), optionally with a direction
 * (from the add-on's mics) and a place (the phone pose at that time, added in the cloud).
 *
 * Where tags come from:
 *  - the user: one tap on a chip, a voice note, or the add-on's button (MRK1) then a chip;
 *  - AutoTagger: candidates from the live audio, shown as chips to confirm / correct / reject.
 *    Unconfirmed candidates are kept as "auto" (weak labels); rejected ones as "auto_rejected"
 *    (negative examples are training data too).
 */
data class SoundTag(val id: String, val tStart: Double, val tEnd: Double, val source: String,
                    val origin: String = "user", // user | auto | auto_confirmed | auto_corrected | auto_rejected | button
                    val confidence: Double? = null, val suggested: String? = null, val text: String = "",
                    val directionDevice: DoubleArray? = null)

object SoundSources {
    /** key -> Hebrew chip label. Stable keys: they are dataset classes. */
    val ALL = linkedMapOf(
        "speech" to "דיבור", "street_traffic" to "תנועה ברחוב", "hvac" to "מזגן / מאוורר", "fridge" to "מקרר",
        "neighbours" to "שכנים", "footsteps" to "צעדים", "door" to "דלת נטרקת", "construction" to "בנייה / קידוח",
        "siren" to "סירנה", "music_tv" to "מוזיקה / טלוויזיה", "dog" to "כלב", "plumbing" to "מים / צנרת",
        "elevator" to "מעלית", "rain_wind" to "גשם / רוח", "aircraft" to "מטוס", "impact" to "מכה / חבטה",
        "silence" to "שקט", "unknown" to "לא ידוע")
    /** Materials as quick chips for the surface in front of the phone (Note kind = material). */
    val MATERIALS = linkedMapOf("concrete" to "בטון", "plaster" to "טיח", "gypsum" to "גבס", "tile" to "אריחים",
        "glass" to "זכוכית", "wood" to "עץ", "curtain" to "וילון", "carpet" to "שטיח", "metal" to "מתכת", "stone" to "אבן")
}

/**
 * Light, explainable candidates from one channel (W / omni) of the live stream, 100 ms frames.
 * Not a classifier: it finds WHEN something happens and guesses a family; the user (or a real model,
 * e.g. CADABRA's sound tagger or YAMNet on the phone, later) names it.
 *  - impulsive: a frame far above the running background, short -> "impact" / "door"
 *  - speech-like: energy in 300-3400 Hz modulated at 2-8 Hz over >= 1 s -> "speech"
 *  - steady tonal/low hum: background rises and stays, spectrum mostly < 300 Hz -> "hvac" / "fridge"
 */
class AutoTagger(private val sampleRate: Int = 48_000) {
    private val frame = sampleRate / 10
    private var bg = Double.NaN
    private val history = ArrayDeque<DoubleArray>() // per frame: [t, levelDb, lowShare, speechBandShare]
    private val out = ArrayList<SoundTag>()
    private var n = 0
    private var open: Triple<String, Double, Double>? = null // source, start, last

    fun candidates(): List<SoundTag> = out.toList()

    /** Feed consecutive samples (float, any scale) starting at scan time t0. Sweeps' times must be skipped by the caller. */
    fun feed(x: FloatArray, t0: Double) {
        var i = 0
        while (i + frame <= x.size) {
            analyse(x, i, t0 + i.toDouble() / sampleRate); i += frame
        }
    }

    private fun analyse(x: FloatArray, off: Int, t: Double) {
        var e = 0.0; var low = 0.0; var band = 0.0
        var lp = 0.0; var lp2 = 0.0; var hp = 0.0; var prev = 0.0
        val aLow = 2 * Math.PI * 300 / sampleRate; val aHigh = 2 * Math.PI * 3400 / sampleRate
        for (k in off until off + frame) {
            val s = x[k].toDouble()
            lp += aLow / (1 + aLow) * (s - lp)               // < 300 Hz
            lp2 += aHigh / (1 + aHigh) * (s - lp2)           // < 3.4 kHz
            hp = lp2 - lp                                    // 300 Hz - 3.4 kHz
            e += s * s; low += lp * lp; band += hp * hp; prev = s
        }
        val db = 10 * log10(e / frame + 1e-20)
        history.addLast(doubleArrayOf(t, db, low / (e + 1e-20), band / (e + 1e-20)))
        if (history.size > 30) history.removeFirst()
        if (bg.isNaN()) bg = db
        val above = db - bg
        val src = when {
            above > 6 && speechLike() -> "speech"
            above > 15 && (history.size < 2 || db - history[history.size - 2][1] > 12) -> "impact"
            above > 4 && low / (e + 1e-20) > 0.7 -> "hvac"
            else -> null
        }
        val o = open
        if (src == null) {
            if (above < 3) bg = 0.98 * bg + 0.02 * db
            // speech has pauses between syllables and words: keep it open across short gaps
            if (o != null && o.first == "speech" && t - o.third <= 0.5) return
            close(t); return
        }
        when {
            o != null && t - o.third <= 0.31 && (o.first == src || (o.first == "speech" && src == "impact")) ->
                open = Triple(o.first, o.second, t)
            // what looked like a hit was the onset of something lasting (a voice, a machine starting)
            o != null && t - o.third <= 0.31 && o.first == "impact" -> open = Triple(src, o.second, t)
            else -> { close(t); open = Triple(src, t, t) }
        }
    }

    private fun speechLike(): Boolean {
        if (history.size < 10) return false
        val lv = history.takeLast(10).map { it[1] }; val m = lv.average()
        val sd = sqrt(lv.sumOf { (it - m) * (it - m) } / lv.size)
        val bandShare = history.takeLast(10).map { it[3] }.average()
        var crossings = 0; for (k in 1 until lv.size) if ((lv[k] - m) * (lv[k - 1] - m) < 0) crossings++
        return bandShare > 0.25 && sd > 2.5 && crossings in 2..9 // 1-4.5 syllable-rate swings per second
    }

    private fun close(now: Double) {
        val o = open ?: return
        open = null
        val dur = o.third - o.second + 0.1
        val keep = when (o.first) { "impact" -> true; "speech" -> dur >= 0.8; else -> dur >= 2.0 }
        if (keep) out += SoundTag("auto${++n}", o.second, o.third + 0.1, o.first, origin = "auto",
            confidence = if (o.first == "impact") 0.6 else 0.4, suggested = o.first)
    }

    fun finish(t: Double) = close(t)
}

/** Apply the user's answer to a chip. */
fun SoundTag.answered(choice: String?): SoundTag = when {
    choice == null -> copy(origin = "auto_rejected")
    choice == suggested -> copy(origin = "auto_confirmed", confidence = 1.0)
    else -> copy(source = choice, origin = "auto_corrected", confidence = 1.0)
}



/** The device's tag button (MRK1, short press): a tag at that moment, shown as a confirmation with
 *  the chips so the user can say what it was (or leave it as a plain mark). */
object Marks {
    fun tag(seq: Int, tScan: Double, kind: Int): SoundTag? =
        if (kind != 1) null else SoundTag("m$seq", tScan, tScan, "unknown", origin = "button")
    fun confirmation(tScan: Double): String {
        val s = tScan.toInt().coerceAtLeast(0)
        return "סומן רגע · %d:%02d".format(s / 60, s % 60)
    }
}
