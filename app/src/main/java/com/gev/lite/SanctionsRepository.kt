package com.gev.lite

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * OFAC Specially Designated Nationals cross-check.
 *
 * Treasury publishes the whole SDN list as one keyless CSV (~5.8 MB, ~19.6k
 * rows). This keeps only what can be matched against data the app already
 * shows — vessel IMO numbers and aircraft registrations — plus the entity
 * names, so a tapped ship or plane can be flagged as sanctioned.
 *
 * Matching is deliberately conservative and self-describing: an IMO or a
 * registration is an exact identifier, while a name is not, so the caller is
 * told which field matched and can present a name hit as the weaker claim.
 */
class SanctionsRepository(private val cacheDir: File) {

    constructor(context: Context) : this(context.cacheDir)

    companion object {
        private const val TAG = "SanctionsRepository"
        private const val CACHE_FILE = "ofac_sdn_v1.json"
        private const val SOURCE_URL =
            "https://sanctionslistservice.ofac.treas.gov/api/download/sdn.csv"
        private const val TIMEOUT_MS = 20_000
        /** The list changes weekly at most; re-downloading daily buys nothing. */
        private const val CACHE_TTL_MS = 7 * 24 * 60 * 60 * 1000L

        /** "Vessel Registration Identification IMO 7406784" inside the remarks. */
        private val IMO_RE = Regex("""\bIMO\s*(\d{7})\b""", RegexOption.IGNORE_CASE)
        private val NON_ALNUM = Regex("""[^A-Z0-9]+""")
    }

    data class Entry(
        val name: String,
        val kind: String,
        val programs: String,
    )

    private class Index(
        val imos: Map<String, Entry>,
        val regs: Map<String, Entry>,
        val names: Map<String, Entry>,
        val builtAtMs: Long,
    )

    @Volatile
    private var index: Index? = null

    /** True once an index is in memory, whatever its age. */
    val ready: Boolean get() = index != null

    /**
     * Loads the list if it is missing or older than a week. Failing is
     * non-fatal: the app keeps working without a sanctions index.
     */
    fun load(forceRefresh: Boolean = false) {
        if (index != null && !forceRefresh) return
        val cached = readCache()
        if (cached != null) {
            index = cached
            if (!forceRefresh &&
                System.currentTimeMillis() - cached.builtAtMs < CACHE_TTL_MS
            ) {
                return
            }
        }
        val body = httpGet(SOURCE_URL) ?: return
        val fresh = parse(body, System.currentTimeMillis()) ?: return
        index = fresh
        writeCache(fresh)
        Log.i(
            TAG,
            "SDN index: ${fresh.imos.size} IMOs, ${fresh.regs.size} registrations, " +
                "${fresh.names.size} names",
        )
    }

    /**
     * Answers one lookup. Returns `{}` when nothing matches, so the caller can
     * treat an empty object as "clear".
     */
    fun matchJson(query: String): String {
        val current = index ?: return "{}"
        val request = runCatching { JSONObject(query) }.getOrNull() ?: return "{}"
        val imo = request.optInt("imo", 0)
        val reg = request.optString("reg", "")
        val name = request.optString("name", "")

        if (imo > 0) {
            current.imos[imo.toString()]?.let { return describe(it, "imo") }
        }
        val normalizedReg = normalizeReg(reg)
        if (normalizedReg.isNotEmpty()) {
            current.regs[normalizedReg]?.let { return describe(it, "registration") }
        }
        val normalizedName = normalizeName(name)
        if (normalizedName.isNotEmpty()) {
            current.names[normalizedName]?.let { return describe(it, "name") }
        }
        return "{}"
    }

    /**
     * Every indexed vessel IMO as a JSON array. The globe marks these hulls
     * without a per-ship bridge call, which would be 800 round trips a refresh.
     * Empty until the list has loaded, so the caller can retry.
     */
    fun imoArrayJson(): String {
        val current = index ?: return ""
        // Both JSONArray(int) and JSONArray(String) overloads misbehave here:
        // the int binds to JSONArray(Object) ("Not a primitive array") and the
        // String one parses its argument as JSON text. Use the no-arg form and
        // let it grow; this list is ~1.5k entries.
        val array = JSONArray()
        for (imo in current.imos.keys) array.put(imo)
        return array.toString()
    }

    private fun describe(entry: Entry, field: String) = JSONObject()
        .put("hit", true)
        .put("field", field)
        .put("name", entry.name)
        .put("kind", entry.kind)
        .put("programs", entry.programs)
        .toString()

    /**
     * The SDN CSV is a flat file with quoted fields that may contain commas and
     * doubled quotes, so it is split by a real scanner rather than `split(',')`.
     */
    private fun parse(body: String, builtAtMs: Long): Index? {
        val imos = HashMap<String, Entry>()
        val regs = HashMap<String, Entry>()
        val names = HashMap<String, Entry>()
        var rows = 0

        for (line in body.lineSequence()) {
            if (line.isBlank()) continue
            val f = splitCsv(line)
            if (f.size < 4) continue
            val name = f[1].trim()
            val kind = f[2].trim().lowercase(Locale.US)
            if (name.isEmpty() || kind.isEmpty()) continue
            val programs = f[3].trim()
            val remarks = f.last()
            val entry = Entry(name = name, kind = kind, programs = programs)
            rows++

            when (kind) {
                "vessel" -> {
                    val imo = IMO_RE.find(remarks)?.groupValues?.get(1)
                    if (imo != null) imos.putIfAbsent(imo, entry)
                    addName(names, name, entry)
                }
                "aircraft" -> {
                    // Field 1 already holds the tail number for aircraft rows.
                    val reg = normalizeReg(name)
                    if (reg.isNotEmpty()) regs.putIfAbsent(reg, entry)
                    addName(names, name, entry)
                }
                // Individuals and organisations have no identifier the app can
                // test against, so only their names are kept, and only for the
                // vessel/aircraft operators that could appear as a callsign.
            }
        }
        if (rows == 0) return null
        return Index(imos, regs, names, builtAtMs)
    }

    private fun addName(target: MutableMap<String, Entry>, name: String, entry: Entry) {
        val key = normalizeName(name)
        if (key.length >= 3) target.putIfAbsent(key, entry)
    }

    /** "EP-GOL" and "EPGOL" are the same aircraft. */
    private fun normalizeReg(raw: String): String =
        raw.uppercase(Locale.US).replace(NON_ALNUM, "")

    private fun normalizeName(raw: String): String =
        raw.uppercase(Locale.US)
            .replace(Regex("""\b(LTD|LLC|INC|CO|COMPANY|CORPORATION|SHIPPING|LINE)\b"""), " ")
            .replace(NON_ALNUM, " ")
            .trim()
            .replace(Regex("""\s+"""), " ")

    /** Quotes are stripped as they are read; a doubled quote is a literal one. */
    private fun splitCsv(line: String): List<String> {
        val out = ArrayList<String>(14)
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quoted && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> {
                    sb.append('"')
                    i++
                }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    private fun readCache(): Index? {
        val file = File(cacheDir, CACHE_FILE)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val arr = root.getJSONArray("entries")
            val imos = HashMap<String, Entry>()
            val regs = HashMap<String, Entry>()
            val names = HashMap<String, Entry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val entry = Entry(
                    name = o.getString("name"),
                    kind = o.optString("kind", ""),
                    programs = o.optString("programs", ""),
                )
                o.optString("imo", "").takeIf { it.isNotEmpty() }?.let { imos[it] = entry }
                o.optString("reg", "").takeIf { it.isNotEmpty() }?.let { regs[it] = entry }
                if (o.optBoolean("named", false)) {
                    addName(names, entry.name, entry)
                }
            }
            Index(
                imos = imos,
                regs = regs,
                names = names,
                builtAtMs = root.optLong("builtAt", 0L),
            )
        }.getOrNull()
    }

    private fun writeCache(index: Index) {
        runCatching {
            // One row per identifier, plus a names flag, so a reload rebuilds
            // the same three maps without re-parsing 5.8 MB of CSV.
            val arr = JSONArray()
            val written = HashSet<String>()
            for ((imo, entry) in index.imos) {
                arr.put(
                    JSONObject()
                        .put("name", entry.name)
                        .put("kind", entry.kind)
                        .put("programs", entry.programs)
                        .put("imo", imo)
                        .put("named", true),
                )
                written.add("imo:$imo")
            }
            for ((reg, entry) in index.regs) {
                arr.put(
                    JSONObject()
                        .put("name", entry.name)
                        .put("kind", entry.kind)
                        .put("programs", entry.programs)
                        .put("reg", reg)
                        .put("named", true),
                )
                written.add("reg:$reg")
            }
            val payload = JSONObject()
                .put("builtAt", index.builtAtMs)
                .put("entries", arr)
            File(cacheDir, CACHE_FILE).writeText(payload.toString())
            Log.i(TAG, "cached ${written.size} sanctions identifiers")
        }.onFailure { Log.w(TAG, "cache write failed: ${it.message}") }
    }

    private fun httpGet(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        return try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "gods-eye-lite/0.1 (Android)")
            conn.setRequestProperty("Accept", "text/csv,*/*")
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "SDN download HTTP ${conn.responseCode}")
                return null
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "SDN download failed: ${e.message}")
            null
        } finally {
            conn.disconnect()
        }
    }
}
