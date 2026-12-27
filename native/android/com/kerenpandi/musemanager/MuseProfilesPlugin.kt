package com.kerenpandi.musemanager

import android.content.Intent
import com.getcapacitor.*
import com.getcapacitor.annotation.CapacitorPlugin

@CapacitorPlugin(name = "MuseProfiles")
class MuseProfilesPlugin : Plugin() {
    @PluginMethod
    fun openProfile(call: PluginCall) {
        val id = call.getInt("profileId")
        val label = call.getString("profileLabel") ?: "Profil"
        if (id == null || id !in 1..100) {
            call.reject("ID profil tidak valid")
            return
        }
        val intent = Intent(context, MuseWebActivity::class.java).apply {
            putExtra(MuseWebActivity.EXTRA_PROFILE_ID, id)
            putExtra(MuseWebActivity.EXTRA_PROFILE_LABEL, label)
        }
        activity.startActivity(intent)
        call.resolve()
    }
}
