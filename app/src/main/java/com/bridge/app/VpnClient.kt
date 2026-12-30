package com.bridge.app

import android.content.SharedPreferences

/** Выбор приложения для запуска. Текущий маршрут определяет Android. */
enum class VpnClient(val title: String, val packageId: String) {
    HAPP("Happ", "com.happproxy"),
    INCY("INCY", "llc.itdev.incy"),
    V2RAYTUN("v2RayTun", "com.v2raytun.android"),
    MANTARAY("MantaRay", "com.mantaray.vpn");

    companion object {
        fun fromPackage(id: String?) = entries.firstOrNull { it.packageId == id } ?: HAPP
    }
}

// Версии до 1.4 хранили настройку в useHapp.
fun SharedPreferences.requiresVpn() = getBoolean("requireVpn", getBoolean("useHapp", true))
