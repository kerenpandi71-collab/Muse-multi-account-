package com.kerenpandi.musemanager;

import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;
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
        JSONArray profiles = new JSONArray();
        try {
            // Capacitor bundel: getArray mengembalikan JSArray (subclass JSONArray), bukan JSONArray.
            com.getcapacitor.JSArray supplied = call.getArray("profiles");
            if (supplied != null) {
                for (int i = 0; i < supplied.length() && i < 100; i++) {
                    JSONObject item = supplied.optJSONObject(i);
                    if (item == null) continue;
                    int profileId = item.optInt("id", -1);
                    String profileLabel = item.optString("label", "Profil " + profileId);
                    if (profileId >= 1 && profileId <= 100) {
                        JSONObject safe = new JSONObject();
                        safe.put("id", profileId);
                        safe.put("label", profileLabel);
                        profiles.put(safe);
                    }
                }
            }
        } catch (Exception ignored) { }
        if (label == null) label = "Profil";
        if (profiles.length() <= 1) {
            profiles = new JSONArray();
            for (int i = 1; i <= 100; i++) {
                try {
                    JSONObject item = new JSONObject();
                    item.put("id", i);
                    item.put("label", i == (id == null ? -1 : id) ? label : String.format(java.util.Locale.US, "Profil %02d", i));
                    profiles.put(item);
                } catch (Exception ignored) { }
            }
        }
        android.content.SharedPreferences saved = getContext().getSharedPreferences("muse_manager_profiles", android.content.Context.MODE_PRIVATE);
        String savedJson = saved.getString("profiles_json", null);
        if (savedJson != null) {
            try {
                JSONArray restored = new JSONArray(savedJson);
                if (restored.length() > 0 && restored.length() <= 100) profiles = restored;
            } catch (Exception ignored) { }
        } else if (profiles.length() > 0) {
            saved.edit().putString("profiles_json", profiles.toString()).apply();
        }
        if (id == null || id < 1 || id > 100) {
            call.reject("ID profil tidak valid");
            return;
        }
        Intent intent = new Intent(getActivity(), MuseWebActivity.class);
        intent.putExtra(MuseWebActivity.EXTRA_PROFILE_ID, id);
        intent.putExtra(MuseWebActivity.EXTRA_PROFILE_LABEL, label);
        intent.putExtra(MuseWebActivity.EXTRA_PROFILES, profiles.toString());
        getActivity().startActivity(intent);
        call.resolve();
        getActivity().finish();
    }

    @PluginMethod
    public void bridgeStatus(PluginCall call) {
        try {
            org.json.JSONObject status = AndroidControlBridge.get(getContext()).statusJson();
            com.getcapacitor.JSObject result = com.getcapacitor.JSObject.fromJSONObject(status);
            call.resolve(result);
        } catch (Exception e) {
            call.reject("Status bridge gagal: " + e.getMessage());
        }
    }

    @PluginMethod
    public void bridgeStop(PluginCall call) {
        AndroidControlBridge.get(getContext()).stop();
        call.resolve();
    }
}
