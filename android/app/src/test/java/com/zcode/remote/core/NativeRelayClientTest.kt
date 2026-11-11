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
    // 这两组是"承载在线上 3.18.0（ws2/token）与 latest canary（/ws/challenge）上
    // 到底能不能启动"的全部：形状错一个字段，配对永远不 matched，而且真机上一次
    // 握手要重新扫码——所以两种模式都要在 JVM 上钉死。

    private fun tokenCreds() = RelayCreds(
        wsUrl = "wss://zcode.z.ai/api/v1/remote/ws2?token=<TOKEN>&mid=<MID>",
        deviceSid = "sid-1",
        passHash = "",
        deviceMid = "<MID>",
        jwt = "<JWT>",
    )

    private fun challengeCreds() = RelayCreds(
        wsUrl = "wss://zcode.z.ai/ws?mid=<MID>",
        deviceSid = "sid-1",
        passHash = "pass-hash",
        deviceMid = "<MID>",
    )

    @Test
    fun authModeFollowsTheEndpointPath() {
        // 模式由页面实际拨的端点决定：ws2 → token（线上 3.18.0），/ws 家族 → challenge（canary）。
        assertEquals(RelayAuthMode.TOKEN, tokenCreds().authMode)
        assertEquals(RelayAuthMode.CHALLENGE, challengeCreds().authMode)
        assertEquals(RelayAuthMode.CHALLENGE, challengeCreds().copy(wsUrl = "wss://zcode.z.ai/ws/remote/abc").authMode)
    }

    @Test
    fun challengeAuthInitKeepsRoleAndMilliseconds() {
        val frame = authInitFrame(challengeCreds(), nowMs = 1_700_000_000_123L)
        assertEquals("terminal", frame.getString("role"))
        assertEquals(1_700_000_000_123L, frame.getLong("client_ts"))
        assertEquals("sid-1", frame.getString("device_sid"))
        // 形状与 canary 页面逐字一致：五个键，不多不少。
        assertEquals(
            setOf("type", "role", "device_sid", "meta", "client_ts"),
            frame.keys().asSequence().toSet(),
        )
        assertEquals(JSONObject().put("platform", "web").put("version", "web").put("name", "mobile-browser").toString(),
            frame.getJSONObject("meta").toString())
    }

    @Test
    fun tokenAuthInitHasNoRoleAndUsesSeconds() {
        // 线上 3.18.0：auth_init 无 role、client_ts 秒（Math.floor(Date.now()/1e3)）。
        val frame = authInitFrame(tokenCreds(), nowMs = 1_700_000_000_123L)
        assertFalse("token 模式没有 role", frame.has("role"))
        assertEquals(1_700_000_000L, frame.getLong("client_ts"))
        assertEquals(
            setOf("type", "device_sid", "meta", "client_ts"),
            frame.keys().asSequence().toSet(),
        )
    }

    @Test
    fun authInitMetaCarriesTheLearnedDesktopVersion() {
        // meta.version = appVersion（桌面版本号）；学到就用，学不到退回 "web"。
        val learned = authInitFrame(challengeCreds(), nowMs = 1L, appVersion = "3.18.0")
        assertEquals("3.18.0", learned.getJSONObject("meta").getString("version"))
        val unknown = authInitFrame(challengeCreds(), nowMs = 1L, appVersion = null)
        assertEquals("web", unknown.getJSONObject("meta").getString("version"))
        val blank = authInitFrame(challengeCreds(), nowMs = 1L, appVersion = "  ")
        assertEquals("web", blank.getJSONObject("meta").getString("version"))
    }

    @Test
    fun carrierUrlRebuildsCredentialsPerMode() {
        // TOKEN：丢掉页面那枚一次性 token，换成现铸的；CHALLENGE：URL 无 token，只重拼 mid。
        assertEquals(
            "wss://zcode.z.ai/api/v1/remote/ws2?token=fresh-token&mid=mid-1",
            carrierWsUrl("wss://zcode.z.ai/api/v1/remote/ws2?token=page-token&mid=page-mid", "fresh-token", "mid-1"),
        )
        assertEquals(
            "wss://zcode.z.ai/ws?mid=mid-1",
            carrierWsUrl("wss://zcode.z.ai/ws?mid=page-mid&legacy-token=whatever", null, "mid-1"),
        )
        assertEquals("wss://zcode.z.ai/ws", carrierWsUrl("wss://zcode.z.ai/ws?mid=page-mid", null, null))
    }

    @Test
    fun heartbeatAndDataFramesMatchBothPageShapes() {
        val now = 1_700_000_000_123L

        // TOKEN（3.18.0）：心跳 {type, client_ts(秒)}，data 外层秒。
        val tokenHeartbeat = pairStatusQueryFrame(RelayAuthMode.TOKEN, "sid-1", now)
        assertEquals(setOf("type", "client_ts"), tokenHeartbeat.keys().asSequence().toSet())
        assertEquals(1_700_000_000L, tokenHeartbeat.getLong("client_ts"))
        val tokenEnvelope = dataEnvelope(JSONObject().put("z", 1), now, RelayAuthMode.TOKEN)
        assertEquals(1_700_000_000L, tokenEnvelope.getLong("client_ts"))

        // CHALLENGE（latest canary）：心跳 {type, device_sid, client_ts(毫秒)}，data 外层毫秒。
        val challengeHeartbeat = pairStatusQueryFrame(RelayAuthMode.CHALLENGE, "sid-1", now)
        assertEquals(setOf("type", "device_sid", "client_ts"), challengeHeartbeat.keys().asSequence().toSet())
        assertEquals(now, challengeHeartbeat.getLong("client_ts"))
        val bare = pairStatusQueryFrame(RelayAuthMode.CHALLENGE, null, now)
        assertFalse(bare.has("device_sid"))
        val challengeEnvelope = dataEnvelope(JSONObject().put("z", 1), now, RelayAuthMode.CHALLENGE)
        assertEquals(now, challengeEnvelope.getLong("client_ts"))
    }
}
