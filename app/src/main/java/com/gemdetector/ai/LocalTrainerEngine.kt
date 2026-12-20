package com.gemdetector.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

enum class MediumType(val labelSi: String) {
    SOIL("පස්"),
    SAND("වැලි"),
    MUD("මඩ"),
    WATER_ONLY("වතුර පමණයි"),
    GRAVEL("බොරළු"),
    MIXED("කවලම්")
}

enum class ClutterType(val labelSi: String) {
    BLACK_ROCK("කළු ගල්"),
    QUARTZ("තිරුවාණ"),
    OTHER("වෙනත් කොට්ටර")
}

data class FeatureSample(
    val medium: MediumType,
    val features: FloatArray
)

data class DetectionResult(
    val status: String,
    val label: String?,
    val confidence: Float,
    val shouldVibrate: Boolean,
    val isDeep: Boolean = false
)

class LocalTrainerEngine(private val context: Context) {
    private val storeFile = File(context.filesDir, "trainer_memory.json")

    private val mediumBaselines = mutableMapOf<MediumType, MutableList<FloatArray>>()
    private val clutterBank = mutableListOf<Pair<ClutterType, FloatArray>>()
    private val targetBank = mutableListOf<Triple<String, MediumType, FloatArray>>()

    init { load() }

    fun trainMediumBaseline(sample: FeatureSample) {
        mediumBaselines.getOrPut(sample.medium) { mutableListOf() }.add(sample.features.copyOf())
        save()
    }

    fun trainClutter(type: ClutterType, features: FloatArray) {
        clutterBank.add(type to features.copyOf())
        save()
    }

    fun trainTarget(name: String, medium: MediumType, features: FloatArray) {
        targetBank.add(Triple(name.trim().ifEmpty { "TAG_${targetBank.size + 1}" }, medium, features.copyOf()))
        save()
    }

    fun counts(): Triple<Int, Int, Int> =
        Triple(mediumBaselines.values.sumOf { it.size }, clutterBank.size, targetBank.size)

    fun evaluate(sample: FeatureSample, deepPeak: Float, deepEnergy: Float): DetectionResult {
        val baseList = mediumBaselines[sample.medium]
        val baseDist = if (!baseList.isNullOrEmpty()) l2(sample.features, meanVec(baseList)) else 0f

        val nearestClutter = clutterBank.minByOrNull { l2(sample.features, it.second) }
        val clutterDist = nearestClutter?.let { l2(sample.features, it.second) } ?: Float.MAX_VALUE

        val nearestTarget = targetBank
            .filter { it.second == sample.medium }
            .minByOrNull { l2(sample.features, it.third) }
            ?: targetBank.minByOrNull { l2(sample.features, it.third) }
        val targetDist = nearestTarget?.let { l2(sample.features, it.third) } ?: Float.MAX_VALUE

        if (clutterDist < 420f && clutterDist <= targetDist) {
            return DetectionResult(
                status = "CLUTTER_SUPPRESSED",
                label = nearestClutter?.first?.labelSi,
                confidence = (1f - (clutterDist / 600f)).coerceIn(0f, 1f),
                shouldVibrate = false
            )
        }

        if (nearestTarget != null && targetDist < 450f) {
            return DetectionResult(
                status = "GEM_MATCH",
                label = nearestTarget.first,
                confidence = (1f - (targetDist / 700f)).coerceIn(0.55f, 1f),
                shouldVibrate = true
            )
        }

        val stability = sample.features.getOrElse(6) { 0f }
        if (baseDist > 550f && stability > 0.65f) {
            return DetectionResult("CANDIDATE", "UNKNOWN_CANDIDATE", 0.7f, shouldVibrate = true)
        }

        val rx2 = sample.features.getOrElse(1) { 1f }
        if (deepEnergy > rx2 * 2.2f && deepPeak > 1200f && stability > 0.65f) {
            return DetectionResult("DEEP_CANDIDATE", "DEEP (>30cm)", 0.65f, shouldVibrate = true, isDeep = true)
        }

        return DetectionResult("NORMAL", null, 0.25f, shouldVibrate = false)
    }

    private fun meanVec(list: List<FloatArray>): FloatArray {
        val len = list[0].size
        val out = FloatArray(len)
        for (v in list) for (i in 0 until len) out[i] += v[i]
        for (i in 0 until len) out[i] /= list.size
        return out
    }

    private fun l2(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        var sum = 0f
        for (i in 0 until n) {
            val d = a[i] - b[i]
            sum += d * d
        }
        return sqrt(sum)
    }

    private fun save() {
        val root = JSONObject()
        val mObj = JSONObject()
        mediumBaselines.forEach { (k, list) ->
            val arr = JSONArray()
            list.takeLast(200).forEach { arr.put(JSONArray(it.toList())) }
            mObj.put(k.name, arr)
        }
        val cArr = JSONArray()
        clutterBank.takeLast(300).forEach { (t, v) ->
            cArr.put(JSONObject().put("type", t.name).put("vec", JSONArray(v.toList())))
        }
        val tArr = JSONArray()
        targetBank.takeLast(200).forEach { (name, m, v) ->
            tArr.put(JSONObject().put("name", name).put("medium", m.name).put("vec", JSONArray(v.toList())))
        }
        root.put("mediums", mObj).put("clutter", cArr).put("targets", tArr)
        storeFile.writeText(root.toString())
    }

    private fun load() {
        if (!storeFile.exists()) return
        val root = JSONObject(storeFile.readText())
        root.optJSONObject("mediums")?.let { mObj ->
            MediumType.entries.forEach { m ->
                mObj.optJSONArray(m.name)?.let { arr ->
                    val list = mutableListOf<FloatArray>()
                    for (i in 0 until arr.length()) {
                        val row = arr.getJSONArray(i)
                        list.add(FloatArray(row.length()) { row.getDouble(it).toFloat() })
                    }
                    mediumBaselines[m] = list
                }
            }
        }
        root.optJSONArray("clutter")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val vArr = o.getJSONArray("vec")
                clutterBank.add(ClutterType.valueOf(o.getString("type")) to FloatArray(vArr.length()) { vArr.getDouble(it).toFloat() })
            }
        }
        root.optJSONArray("targets")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val vArr = o.getJSONArray("vec")
                targetBank.add(
                    Triple(
                        o.getString("name"),
                        MediumType.valueOf(o.getString("medium")),
                        FloatArray(vArr.length()) { vArr.getDouble(it).toFloat() }
                    )
                )
            }
        }
    }
}
