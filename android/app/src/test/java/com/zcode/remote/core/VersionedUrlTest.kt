package com.zcode.remote.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 回写的形状判定。每条都对应一种"会在真机上写坏凭据"的错法：写了别的导航、
 * 把参数增删当成换版本、或把解码后相等的写进 URL。
 */
class VersionedUrlTest {

    private val stored =
        "https://zcode.z.ai/remote/v4?app_version=4.0.0&sid=s1&mid=m1&name=n"

    @Test
    fun `only app_version changed is accepted`() {
        val next =
            "https://zcode.z.ai/remote/v4?app_version=4.2.0&sid=s1&mid=m1&name=n"
        assertEquals(next, VersionedUrl.replacedAppVersionOnly(stored, next))
    }

    @Test
    fun `parameter order does not matter`() {
        val next =
            "https://zcode.z.ai/remote/v4?name=n&mid=m1&sid=s1&app_version=4.2.0"
        assertEquals(next, VersionedUrl.replacedAppVersionOnly(stored, next))
    }

    @Test
    fun `any other value change is rejected`() {
        val next =
            "https://zcode.z.ai/remote/v4?app_version=4.2.0&sid=OTHER&mid=m1&name=n"
        assertNull(VersionedUrl.replacedAppVersionOnly(stored, next))
    }

    @Test
    fun `added or removed parameter is rejected`() {
        val added =
            "https://zcode.z.ai/remote/v4?app_version=4.2.0&sid=s1&mid=m1&name=n&embedded=app"
        assertNull(VersionedUrl.replacedAppVersionOnly(stored, added))
        val removed =
            "https://zcode.z.ai/remote/v4?app_version=4.2.0&sid=s1&mid=m1"
        assertNull(VersionedUrl.replacedAppVersionOnly(stored, removed))
    }

    @Test
    fun `different host path or scheme is rejected`() {
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored, "https://evil.z.ai/remote/v4?app_version=4.2.0&sid=s1&mid=m1&name=n",
            ),
        )
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored, "https://zcode.z.ai/other?app_version=4.2.0&sid=s1&mid=m1&name=n",
            ),
        )
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored, "http://zcode.z.ai/remote/v4?app_version=4.2.0&sid=s1&mid=m1&name=n",
            ),
        )
    }

    @Test
    fun `missing or unchanged version is rejected`() {
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored, "https://zcode.z.ai/remote/v4?sid=s1&mid=m1&name=n",
            ),
        )
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored, "https://zcode.z.ai/remote/v4?app_version=4.0.0&sid=s1&mid=m1&name=n",
            ),
        )
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored, "https://zcode.z.ai/remote/v4?app_version=&sid=s1&mid=m1&name=n",
            ),
        )
    }

    @Test
    fun `encoded forms are compared as raw bytes`() {
        // `%2D` 解出来是 `-`，但它不是同一个字节串；写回会静默改变 URL。
        assertNull(
            VersionedUrl.replacedAppVersionOnly(
                stored,
                "https://zcode.z.ai/remote/v4?app_version=4.2.0&sid=s1&mid=m1&name=n%2Dx",
            ),
        )
    }

    @Test
    fun `identical or empty input is rejected`() {
        assertNull(VersionedUrl.replacedAppVersionOnly(stored, stored))
        assertNull(VersionedUrl.replacedAppVersionOnly(null, stored))
        assertNull(VersionedUrl.replacedAppVersionOnly(stored, ""))
        assertNull(VersionedUrl.replacedAppVersionOnly("not a url", stored))
    }
}
