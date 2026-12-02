package com.k.phonefileserver;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(FileServerPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
