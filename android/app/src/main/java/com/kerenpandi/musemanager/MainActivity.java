package com.kerenpandi.musemanager;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(android.os.Bundle savedInstanceState) {
        registerPlugin(MuseProfilesPlugin.class);
        super.onCreate(savedInstanceState);
    }}
