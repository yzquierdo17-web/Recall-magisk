package io.github.yzquierdo17.recall

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup

enum class RecordMode(val label: String) {
    ALL("All calls"),
    UNKNOWN_ONLY("Unknown numbers"),
    CONTACTS_ONLY("Contacts only"),
}

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("recall", Context.MODE_PRIVATE)

    var autoRecord: Boolean
        get() = sp.getBoolean("auto_record", true)
        set(v) = sp.edit().putBoolean("auto_record", v).apply()

    var mode: RecordMode
        get() = runCatching { RecordMode.valueOf(sp.getString("mode", null)!!) }.getOrDefault(RecordMode.ALL)
        set(v) = sp.edit().putString("mode", v.name).apply()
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
