package com.phoneshare.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

public class SettingsShortcutActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            Logx.INSTANCE.add("启动：设置地址 经中转页");
        } catch (Throwable ignored) {}
        Intent i = new Intent(this, ChatActivity.class);
        i.setAction("com.phoneshare.app.SETTINGS");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }
}
