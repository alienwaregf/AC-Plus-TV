package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

public final class Config {
    static final String SETTINGS_NAME = "launcher_settings";

    private Config() {
    }

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE);
    }

}
