package com.bridge.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.openrad.mobile.engine.Identity
import com.openrad.mobile.engine.IdentityStore
import com.openrad.mobile.engine.Ip
import com.openrad.mobile.engine.RegistrationPendingException
import com.openrad.mobile.engine.hexToBytes
import com.openrad.mobile.engine.toHex
import org.json.JSONObject

internal class RadIdentityStore(context: Context) : IdentityStore {
    private val prefs: SharedPreferences by lazy {
        EncryptedSharedPreferences.create(
            context,
            "bridge_openrad_identity",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    @Synchronized override fun load(): Identity? {
        val text = prefs.getString(KEY, null) ?: return null
        if (text == PENDING) throw RegistrationPendingException()
        val json = JSONObject(text)
        return Identity(
            java.lang.Long.parseUnsignedLong(json.getString("rid")),
            Ip.parse(json.getString("vip")),
            json.getString("name"),
            hexToBytes(json.getString("address")),
            hexToBytes(json.getString("credential")),
            json.getString("server"),
        )
    }

    @Synchronized override fun save(identity: Identity) {
        val json = JSONObject()
            .put("rid", java.lang.Long.toUnsignedString(identity.rid))
            .put("vip", Ip.format(identity.vip))
            .put("name", identity.nodeName)
            .put("address", identity.address.toHex())
            .put("credential", identity.credential.toHex())
            .put("server", identity.serverAddress)
        check(prefs.edit().putString(KEY, json.toString()).commit()) { "Не удалось сохранить узел Radmin VPN" }
    }

    @Synchronized override fun markRegistrationPending() {
        val current = prefs.getString(KEY, null)
        check(current == null || current == PENDING)
        check(prefs.edit().putString(KEY, PENDING).commit()) { "Не удалось сохранить состояние регистрации" }
    }

    @Synchronized override fun clear() {
        check(prefs.edit().remove(KEY).commit()) { "Не удалось удалить узел Radmin VPN" }
    }

    private companion object {
        const val KEY = "identity"
        const val PENDING = "pending-registration"
    }
}
