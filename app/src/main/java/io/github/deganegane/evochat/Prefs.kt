package io.github.deganegane.evochat

import android.content.Context

object Prefs {
    const val DEFAULT_SERVER = "https://evo-x2.tailf9b5c0.ts.net"
    private fun sp(c: Context) = c.getSharedPreferences("evo", Context.MODE_PRIVATE)

    fun server(c: Context): String = (sp(c).getString("server", null) ?: DEFAULT_SERVER).trimEnd('/')
    fun setServer(c: Context, url: String) = sp(c).edit().putString("server", url.trim().trimEnd('/')).apply()

    fun lockEnabled(c: Context) = sp(c).getBoolean("lock", true)
    fun setLockEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean("lock", on).apply()
}
