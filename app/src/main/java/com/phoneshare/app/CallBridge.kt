package com.phoneshare.app

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * 页面桥：window.AndroidCall（原生通话）。
 * 每个方法先检查主页面域名是否在放行名单，否则返回 "err:origin"。
 * 所有方法立即返回 "ok" 或 "err:原因"；耗时结果通过事件（src:"call"）回到页面。
 *
 * 事件投递：视频页在聊天页 iframe(vcF) 里，所以由主框架转发
 * postMessage({source:'vcall', type:'call', s:<事件 JSON 字符串>})；顶层视频页则调 window.__callEvent(s)。
 */
class CallBridge(
    activity: Activity,
    webView: WebView,
    private val hostsProvider: ShareBridge.HostsProvider
) {
    private val actRef = WeakReference(activity)
    private val wvRef = WeakReference(webView)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var mainHost: String = ""

    init {
        NativeCall.emitter = { json -> dispatch(json) }
    }

    fun setMainUrl(url: String?) {
        mainHost = hostOf(url)
    }

    fun release() {
        // Activity 销毁：不结束通话（前台服务还在），只是暂时没有页面接事件；新页面用 attach() 重新绑定
        NativeCall.emitter = null
    }

    private fun hostOf(url: String?): String {
        if (url.isNullOrEmpty()) return ""
        return try { android.net.Uri.parse(url).host?.lowercase() ?: "" } catch (_: Throwable) { "" }
    }

    private fun originOk(): Boolean {
        val host = mainHost
        val allowed = hostsProvider.allowedHosts().map { it.lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (host.isEmpty() || allowed.isEmpty()) {
            Logx.add("CallBridge origin 拒绝: host=$host allowed=$allowed")
            return false
        }
        val ok = allowed.any { a -> host == a || host.endsWith(".$a") }
        if (!ok) Logx.add("CallBridge origin 拒绝: host=$host allowed=$allowed")
        return ok
    }

    private fun bad(): String = "err:origin"

    private fun ctx(): android.content.Context? =
        actRef.get()?.applicationContext ?: wvRef.get()?.context?.applicationContext

    // ------------------------------------------------------------ 查询

    @JavascriptInterface
    fun info(): String {
        if (!originOk()) return JSONObject().put("ok", false).put("why", "origin").toString()
        val c = ctx() ?: return JSONObject().put("ok", false).put("why", "ctx").toString()
        return try { NativeCall.info(c) } catch (e: Throwable) {
            JSONObject().put("ok", false).put("why", String.format("%s", e.message)).toString()
        }
    }

    @JavascriptInterface
    fun attach(): String {
        if (!originOk()) return JSONObject().put("alive", false).put("why", "origin").toString()
        // 页面重新绑定：事件通道重新指向当前这个桥
        NativeCall.emitter = { json -> dispatch(json) }
        return try { NativeCall.attach() } catch (e: Throwable) {
            JSONObject().put("alive", false).toString()
        }
    }

    // ------------------------------------------------------------ 会话

    @JavascriptInterface
    fun open(cfgJson: String): String {
        if (!originOk()) return bad()
        val c = ctx() ?: return "err:ctx"
        NativeCall.emitter = { json -> dispatch(json) }
        return try { NativeCall.open(c, cfgJson) } catch (e: Throwable) { "err:" + e.message }
    }

    @JavascriptInterface
    fun close(reason: String): String {
        if (!originOk()) return bad()
        return try { NativeCall.close(reason) } catch (e: Throwable) { "err:" + e.message }
    }

    // ------------------------------------------------------------ 协商

    @JavascriptInterface
    fun createOffer(optsJson: String): String =
        if (!originOk()) bad() else guard { NativeCall.createOffer(optsJson) }

    @JavascriptInterface
    fun createAnswer(rid: String): String =
        if (!originOk()) bad() else guard { NativeCall.createAnswer(rid) }

    @JavascriptInterface
    fun setLocal(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setLocal(json) }

    @JavascriptInterface
    fun setRemote(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setRemote(json) }

    @JavascriptInterface
    fun addCandidate(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.addCandidate(json) }

    @JavascriptInterface
    fun dcSend(text: String): String =
        if (!originOk()) bad() else guard { NativeCall.dcSend(text) }

    // ------------------------------------------------------------ 发送参数 / 采集 / 音频

    @JavascriptInterface
    fun setVideoParams(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setVideoParams(json) }

    @JavascriptInterface
    fun setCaptureFormat(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setCaptureFormat(json) }

    @JavascriptInterface
    fun setCodecPrefs(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setCodecPrefs(json) }

    @JavascriptInterface
    fun setJitterTarget(ms: Int): String =
        if (!originOk()) bad() else guard { NativeCall.setJitterTarget(ms) }

    @JavascriptInterface
    fun setZoom(v: String): String {
        if (!originOk()) return bad()
        val d = v.toDoubleOrNull() ?: return "err:arg"
        return guard { NativeCall.setZoom(d) }
    }

    @JavascriptInterface
    fun switchCam(to: String): String =
        if (!originOk()) bad() else guard { NativeCall.switchCam(to) }

    @JavascriptInterface
    fun camEnable(on: Boolean): String =
        if (!originOk()) bad() else guard { NativeCall.camEnable(on) }

    @JavascriptInterface
    fun micEnable(on: Boolean): String =
        if (!originOk()) bad() else guard { NativeCall.micEnable(on) }

    @JavascriptInterface
    fun setAudioRoute(route: String): String =
        if (!originOk()) bad() else guard { NativeCall.setAudioRoute(route) }

    // ------------------------------------------------------------ 画面位置（由聊天页顶层算好坐标）

    @JavascriptInterface
    fun setBitrate(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setBitrate(json) }

    @JavascriptInterface
    fun getStats(): String =
        if (!originOk()) bad() else guard { NativeCall.requestStats() }

    @JavascriptInterface
    fun setIce(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setIce(json) }

    @JavascriptInterface
    fun setLocalRect(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setLocalRect(json) }

    @JavascriptInterface
    fun setView(json: String): String =
        if (!originOk()) bad() else guard { NativeCall.setView(json) }

    // ------------------------------------------------------------ 内部

    private inline fun guard(f: () -> String): String =
        try { f() } catch (e: Throwable) { "err:" + e.javaClass.simpleName + " " + e.message }

    private fun dispatch(json: String) {
        val wv = wvRef.get() ?: return
        val quoted = JSONObject.quote(json)
        val js = "(function(){var s=" + quoted + ";" +
            "if(window.__callEvent){try{window.__callEvent(s);return 2;}catch(e){}}" +
            "var F=document.getElementById('vcF');" +
            "if(F&&F.contentWindow){F.contentWindow.postMessage({source:'vcall',type:'call',s:s},'*');return 1;}" +
            "return 0;})()"
        main.post {
            try {
                wv.evaluateJavascript(js, null)
            } catch (e: Throwable) {
                Logx.add("CallBridge eval: " + e.message)
            }
        }
    }
}
