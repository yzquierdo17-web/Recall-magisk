package io.github.yzquierdo17.recall

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import org.json.JSONObject

enum class RecordMode(val label: String) {
    ALL("All calls"),
    UNKNOWN_ONLY("Unknown numbers"),
    CONTACTS_ONLY("Contacts only"),
}

/** A per-number override that beats the general mode. */
enum class NumberRule { DEFAULT, ALWAYS, NEVER }

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("recall", Context.MODE_PRIVATE)

    var autoRecord: Boolean
        get() = sp.getBoolean("auto_record", true)
        set(v) = sp.edit().putBoolean("auto_record", v).apply()

    var mode: RecordMode
        get() = runCatching { RecordMode.valueOf(sp.getString("mode", null)!!) }.getOrDefault(RecordMode.ALL)
        set(v) = sp.edit().putString("mode", v.name).apply()

    var appLock: Boolean
        get() = sp.getBoolean("app_lock", false)
        set(v) = sp.edit().putBoolean("app_lock", v).apply()

    var autoTranscribe: Boolean
        get() = sp.getBoolean("auto_transcribe", false)
        set(v) = sp.edit().putBoolean("auto_transcribe", v).apply()

    fun ruleFor(number: String): NumberRule {
        val key = normalize(number).ifEmpty { return NumberRule.DEFAULT }
        val rules = JSONObject(sp.getString("rules", "{}")!!)
        return runCatching { NumberRule.valueOf(rules.getString(key)) }.getOrDefault(NumberRule.DEFAULT)
    }

    fun setRule(number: String, rule: NumberRule) {
        val key = normalize(number).ifEmpty { return }
        val rules = JSONObject(sp.getString("rules", "{}")!!)
        if (rule == NumberRule.DEFAULT) rules.remove(key) else rules.put(key, rule.name)
        sp.edit().putString("rules", rules.toString()).apply()
    }

    /** Should a call with this number be kept, given its contact name (or null)? */
    fun shouldRecord(number: String, contactName: String?): Boolean = when (ruleFor(number)) {
        NumberRule.ALWAYS -> true
        NumberRule.NEVER -> false
        NumberRule.DEFAULT -> when (mode) {
            RecordMode.ALL -> true
            RecordMode.UNKNOWN_ONLY -> contactName == null
            RecordMode.CONTACTS_ONLY -> contactName != null
        }
    }

    /** Compares numbers by their last 10 digits, so +1 555… and 555… match. */
    private fun normalize(number: String) = number.filter(Char::isDigit).takeLast(10)
}

object Contacts {
    /** Returns the contact's name for a number, or null if unknown / no permission. */
    fun nameFor(ctx: Context, number: String): String? {
        if (number.isBlank()) return null
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
    }
}
