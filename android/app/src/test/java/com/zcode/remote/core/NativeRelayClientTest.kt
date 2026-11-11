package com.zcode.remote.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * relayProof 与页面实现逐字对齐的回归锚（docs/05 快照 @4696180）：
 * `base64url(HMAC-SHA256(key=passHash, msg=nonce|role|deviceSid))`，无填充。
 * 向量由 node crypto 以同一算法离线生成（2026-09-13）。
 */
class NativeRelayClientTest {

    @Test
    fun proofMatchesThePageAlgorithm() {
        assertEquals(
            "zjwQIGBnBdXIw4FjcrL2CWJ1_wgs_uObTtQcpvWWQOY",
            relayProof("test-pass-hash", "test-nonce-1", "terminal", "device-001"),
        )
        assertEquals(
            "nBirF2y2KBlcYo75gGzHqv6xurhVxksEUU3y7KrBTK0",
            relayProof("abc", "2026-09-13T01:00:00Z", "terminal", "sid-xyz"),
        )
    }

    @Test
    fun differentRolesChangeTheProof() {
        val withTerminal = relayProof("hash", "nonce", "terminal", "sid")
        val withOther = relayProof("hash", "nonce", "controller", "sid")
        assert(withTerminal != withOther)
    }

    // ------------------------------------------------------- latest 认证（2026-11-11）
    //
    // 这两条是"承载在新协议上到底能不能启动"的全部：形状错一个字段，配对永远
    // 不 matched，而且真机上一次握手要重新扫码——所以形状必须在 JVM 上钉死。
    // latest 页面（2026-11-11 审计）：URL token 已废除，端点 wss://<host>/ws?mid=…，
    // client_ts 全毫秒，心跳带 device_sid，鉴权 = auth_challenge/proof。

    private fun creds() = RelayCreds(
        wsUrl = "wss://zcode.z.ai/ws?mid=<MID>",
        deviceSid = "sid-1",
        passHash = "pass-hash",
        deviceMid = "<MID>",
    )

    @Test
    fun authInitKeepsRoleAndMilliseconds() {
        val frame = authInitFrame(creds(), nowMs = 1_700_000_000_123L)
        assertEquals("terminal", frame.getString("role"))
        assertEquals(1_700_000_000_123L, frame.getLong("client_ts"))
        assertEquals("sid-1", frame.getString("device_sid"))
        // 形状与页面逐字一致：五个键，不多不少。
        assertEquals(
            setOf("type", "role", "device_sid", "meta", "client_ts"),
            frame.keys().asSequence().toSet(),
        )
        assertEquals(JSONObject().put("platform", "web").put("version", "web").put("name", "mobile-browser").toString(),
            frame.getJSONObject("meta").toString())
    }

    @Test
    fun authInitMetaCarriesTheLearnedDesktopVersion() {
        // meta.version = appVersion（桌面版本号）；学到就用，学不到退回 "web"。
        val learned = authInitFrame(creds(), nowMs = 1L, appVersion = "3.17.2")
        assertEquals("3.17.2", learned.getJSONObject("meta").getString("version"))
        val unknown = authInitFrame(creds(), nowMs = 1L, appVersion = null)
        assertEquals("web", unknown.getJSONObject("meta").getString("version"))
        val blank = authInitFrame(creds(), nowMs = 1L, appVersion = "  ")
        assertEquals("web", blank.getJSONObject("meta").getString("version"))
    }

    @Test
    fun carrierUrlKeepsOnlyTheMidQuery() {
        // latest 端点没有 URL token：鉴权在 auth_challenge/proof。页面移交的 wsUrl
        // 带着它自己的查询串（mid、历史遗留 token 等），原生丢掉后只重拼 mid。
        val base = "wss://zcode.z.ai/ws?mid=page-mid&legacy-token=whatever"
        assertEquals("wss://zcode.z.ai/ws?mid=mid-1", carrierWsUrl(base, "mid-1"))
        assertEquals("wss://zcode.z.ai/ws", carrierWsUrl(base, null))
    }

    @Test
    fun heartbeatAndDataFramesMatchThePageShape() {
        // latest 页面：心跳 {type, device_sid, client_ts(毫秒)}，业务帧外层
        // {type:'data', payload, client_ts(毫秒)}（页面 sendPairStatusQuery / prepare）。
        val now = 1_700_000_000_123L
        val query = pairStatusQueryFrame("sid-1", now)
        assertEquals(setOf("type", "device_sid", "client_ts"), query.keys().asSequence().toSet())
        assertEquals("pair_status_query", query.getString("type"))
        assertEquals("sid-1", query.getString("device_sid"))
        assertEquals(now, query.getLong("client_ts"))
        // 无 sid 时缺省不带字段（页面只在配置了 mid/sid 时才带）。
        val bare = pairStatusQueryFrame(null, now)
        assertFalse(bare.has("device_sid"))

        val payload = JSONObject().put("zcode_type", "workspace-bridge-open")
        val envelope = dataEnvelope(payload, now)
        assertEquals(setOf("type", "payload", "client_ts"), envelope.keys().asSequence().toSet())
        assertEquals("data", envelope.getString("type"))
        assertEquals(now, envelope.getLong("client_ts"))
        assertEquals(payload, envelope.getJSONObject("payload"))
    }
}
