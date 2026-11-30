package com.phoneshare.app.relay

/** 原生会话的公共接口：中继高速（RelaySession）和直连高速（DirectSession）共用 NativeRelay 里的同一个会话槽。 */
interface NativeSession {
    fun isBusy(): Boolean
    fun sendMsg(text: String): Boolean
    fun sendFile(fid: String, size: Long, src: RudpSource): Boolean
    fun recvFile(fid: String, size: Long, sink: RudpSink): Boolean
    fun cancel(fid: String)
    fun setRate(kbps: Int)
    fun onNetworkChanged()
    fun close()
}
