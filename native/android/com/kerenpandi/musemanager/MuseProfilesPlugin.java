package com.kerenpandi.musemanager;

import android.content.Intent;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

@CapacitorPlugin(name = "MuseProfiles")
public class MuseProfilesPlugin extends Plugin {
    @PluginMethod
    public void openProfile(PluginCall call) {
        Integer id = call.getInt("profileId");
        String label = call.getString("profileLabel");
        if (label == null) label = "Profil";
        if (id == null || id < 1 || id > 100) {
            call.reject("ID profil tidak valid");
            return;
        }
        Intent intent = new Intent(getActivity(), MuseWebActivity.class);
        intent.putExtra(MuseWebActivity.EXTRA_PROFILE_ID, id);
        intent.putExtra(MuseWebActivity.EXTRA_PROFILE_LABEL, label);
        getActivity().startActivity(intent);
        call.resolve();
    }
}
