package se.gendut.klipp

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * String resources outside composition (engine messages, toasts, labels built in plain functions). Inside a composable,
 * use stringResource / pluralStringResource instead. English is the default (res/values), Swedish in res/values-sv.
 */
object Str {
    @SuppressLint("StaticFieldLeak")
    @Volatile private var app: Context? = null

    fun init(context: Context) { app = context.applicationContext }

    /**
     * The application given to [init] (MainActivity does it), else the process's current one: before that, and in tests.
     * The latter is asked for each time and never kept – every test has an application of its own, in its own language.
     */
    private val ctx: Context
        get() = app ?: Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Context

    fun t(@StringRes id: Int, vararg args: Any): String = ctx.getString(id, *args)

    /** The text as it is, never formatted (a plain % in it stays as it is: the help texts). */
    fun raw(@StringRes id: Int): String = ctx.getString(id)

    fun p(@PluralsRes id: Int, count: Int, vararg args: Any): String = ctx.resources.getQuantityString(id, count, *args)

    /**
     * The display name for a value that is saved in projects under its original (Swedish) name – the first node's
     * label, the built-in LUT and font names. What is saved never changes; only what is shown follows the language.
     */
    fun name(stored: String): String = when (stored) {
        "Primär" -> t(R.string.names_node_primary)
        "Blekt" -> t(R.string.names_lut_bleach)
        "Sans fet" -> t(R.string.names_font_sans_bold)
        "Smal" -> t(R.string.names_font_condensed)
        "Lätt" -> t(R.string.names_font_light)
        "Handskrift" -> t(R.string.names_font_handwriting)
        "Avslappnad" -> t(R.string.names_font_casual)
        else -> stored
    }

    /** What to say when something over the network failed: without a connection, that – not the system's "Unable to resolve host …". */
    fun netError(e: Throwable): String {
        var c: Throwable? = e
        while (c != null) {
            if (c is java.net.UnknownHostException || c is java.net.ConnectException || c is java.net.NoRouteToHostException) return t(R.string.app_no_internet)
            if (c is java.net.SocketTimeoutException) return t(R.string.app_net_timeout)
            c = c.cause.takeIf { it !== c }
        }
        return e.message ?: e.javaClass.simpleName
    }
}
