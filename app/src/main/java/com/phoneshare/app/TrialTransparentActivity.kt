package com.phoneshare.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** 试验2b：由后台或通知拉起后再请求录屏。试完删除。 */
class TrialTransparentActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = intent?.getStringExtra("src") ?: ""
        TrialLog.line(this, "已启动 src=$src")
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            val intent = if (Build.VERSION.SDK_INT >= 34) {
                mpm.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                mpm.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ)
        } catch (e: Throwable) {
            TrialLog.line(this, "发起录屏失败 " + e.javaClass.simpleName)
            finish()
        }
    }

    @Deprecated("试验用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ) {
            TrialLog.line(this, "后台录屏结果 resultCode=$resultCode ok=${resultCode == RESULT_OK}")
            finish()
        }
    }

    companion object {
        private const val REQ = 4102
    }
}
