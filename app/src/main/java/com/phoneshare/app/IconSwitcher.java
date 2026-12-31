package com.phoneshare.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** 更换桌面图标与名字：在清单里的几个 activity-alias 之间切换。 */
final class IconSwitcher {
    private static final String[] ALIAS = {"IconSiyu", "IconChunlian", "IconQingchuan", "IconLianzhi", "IconHuayu"};
    private static final int[] ICON = {R.mipmap.ic_launcher, R.mipmap.ic_chunlian,
            R.mipmap.ic_qingchuan, R.mipmap.ic_lianzhi, R.mipmap.ic_huayu};
    private static final int[] NAME = {R.string.app_name, R.string.icon_chunlian,
            R.string.icon_qingchuan, R.string.icon_lianzhi, R.string.icon_huayu};

    private static ComponentName component(Activity a, int i) {
        return new ComponentName(a.getPackageName(), "com.phoneshare.app." + ALIAS[i]);
    }

    private static int current(Activity a) {
        PackageManager pm = a.getPackageManager();
        for (int i = 1; i < ALIAS.length; i++) {
            if (pm.getComponentEnabledSetting(component(a, i))
                    == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return i;
        }
        return 0;
    }

    static void show(final Activity a) {
        final float dp = a.getResources().getDisplayMetrics().density;
        final int now = current(a);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (12 * dp), (int) (12 * dp), (int) (12 * dp), 0);
        final AlertDialog d = new AlertDialog.Builder(a)
                .setTitle("更换图标")
                .setView(box)
                .setNegativeButton("取消", null)
                .create();
        LinearLayout row = null;
        for (int i = 0; i < ALIAS.length; i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(a);
                box.addView(row);
            }
            final int pick = i;
            LinearLayout cell = new LinearLayout(a);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(0, (int) (10 * dp), 0, (int) (10 * dp));
            ImageView img = new ImageView(a);
            img.setImageResource(ICON[i]);
            cell.addView(img, new LinearLayout.LayoutParams((int) (72 * dp), (int) (72 * dp)));
            TextView name = new TextView(a);
            name.setText(a.getString(NAME[i]) + (i == now ? " ✓" : ""));
            name.setGravity(Gravity.CENTER);
            name.setTextSize(15);
            cell.addView(name);
            cell.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    d.dismiss();
                    if (pick != now) confirm(a, pick);
                }
            });
            row.addView(cell, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        d.show();
    }

    private static void confirm(final Activity a, final int pick) {
        if (ShareService.Companion.getRunning()) {
            Toast.makeText(a, "正在共享，结束后再更换图标", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(a)
                .setMessage("换成“" + a.getString(NAME[pick]) + "”？桌面可能要几秒才刷新，图标位置也可能改变。通话中请先挂断。")
                .setPositiveButton("更换", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface di, int which) {
                        apply(a, pick);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void apply(Activity a, int pick) {
        PackageManager pm = a.getPackageManager();
        try {
            // 先启用新入口，再停用其余，避免桌面上一个入口都没有
            pm.setComponentEnabledSetting(component(a, pick),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
            for (int i = 0; i < ALIAS.length; i++) {
                if (i == pick) continue;
                pm.setComponentEnabledSetting(component(a, i),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
            }
            Toast.makeText(a, "已更换", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(a, "更换失败", Toast.LENGTH_SHORT).show();
        }
    }
}
